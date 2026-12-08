package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.utils.ReviewTrace;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 法务检索服务（从 Milvus 读 law_case_kb）。
 *
 * <p>【2026-11-21 第三轮】检索层升级：</p>
 * <ol>
 *   <li>透传新增的 effectiveDateType / validityStatus / documentType / practiceArea 四个元数据；</li>
 *   <li>查询里出现条号（第X条）或明确法名（《…》/「XX法」）时，先扩大召回再按"精确匹配"加权重排。</li>
 * </ol>
 *
 * <p>【2026-11-24 第四轮】法名抽取修复：</p>
 * <ol>
 *   <li>裸法名正则新增"法典"后缀，并加单字负向断言，排除"法院 / 法官 / 法定 / 法律 / 法规"等非法律名；</li>
 *   <li>新增 LAW_NAME_NOISE 过滤，含口语虚词的候选直接丢弃；</li>
 *   <li>新增回标校验 verifyLawName：粗抽的法名必须能在召回候选的 lawName 里找到，否则判为误抽丢弃；</li>
 *   <li>区分 broadMode 与 exactMode，非精确模式仍截回 topK 条，返回条数不变。</li>
 * </ol>
 *
 * <p>【2026-11-26 第五轮】扩池解耦 + 法名正则收紧：</p>
 * <ol>
 *   <li>【核心】扩池（fetchK）不再依赖"是否抽到条号 / 法名"，改为对所有查询统一放大。
 *       旧逻辑下"人身损害赔偿中残疾赔偿金怎么计算？"这类既无条号、又无法名的口语化提问只召回 topK 条，
 *       期望法条只要在稠密或稀疏任一路排到第 6 名，就根本不进入融合，直接被淘汰。
 *       RRF 是按各路名次融合的，只有把候选池拉大，靠后但在另一路靠前的切片才有机会进 Top5。</li>
 *   <li>裸法名正则新增 (?<![违合非不司]) 负向后行断言，避免"个人信息被违法"里的"违法"被当成法名
 *       （旧版本正是靠这个误抽凑巧触发了扩池，属于运气，不能依赖）。</li>
 *   <li>非精确模式（无条号、也无经校验的法名）仍按原水位召回后截回 topK 条，返回条数不变。</li>
 * </ol>
 * <p>注意：普通语义查询（不带条号、不带明确法名）现在也会多召回候选再截回 topK，
 * 融合结果的名次会随候选池变化，评测基线请以本轮结果为准重跑。</p>
 *
 * <p>【2026-11-26 第六轮】非精确查询也加法名重合加权：</p>
 * <ol>
 *   <li>【核心】此前只有 exactMode（查询带条号或经校验法名）才重排，占绝大多数的口语化提问
 *       直接按融合原始分截回 topK。而 RRF 融合后只剩"名次分"（相邻名次约差 0.016），
 *       查询与法名的字面重合信息在融合中丢失，导致《个人信息保护法》这类与查询字面
 *       高度重合的专法，反而排在泛泛而谈的通用大法之后。</li>
 *   <li>新增 overlapBonus：按"查询与法名剔除通用词后的最长公共子串长度"线性加权
 *       （每字 0.02、上限 0.08），并扣减法名过长带来的信噪比衰减；对所有查询生效，
 *       精确模式下再叠加条号 / 法名命中权重。</li>
 *   <li>剔除"赔偿 / 责任 / 纠纷"这类通用词后再匹配，避免它们把国家赔偿法、
 *       刑事赔偿解释等噪声法条一起抬上来。</li>
 * </ol>
 * <p>注意：本轮起非精确查询的返回顺序也会变化（原本是融合原始序），
 * 评测基线请以本轮结果为准重跑。</p>
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class LawRetrievalService {

    @Autowired
    @Qualifier("lawCaseEmbeddingStore")
    private MilvusV2EmbeddingStore contractStore;

    @Autowired
    private EmbeddingModel embeddingModel;

    /** 查询里的条号：第二百九十一条 */
    private static final Pattern QUERY_ARTICLE = Pattern.compile("第[一二三四五六七八九十百千零]+条");
    /** 查询里的书名号法名：《中华人民共和国刑事诉讼法》 */
    private static final Pattern QUERY_LAW_BOOK = Pattern.compile("《([^》]{2,40})》");
    /**
     * 查询里的裸法名：以"法 / 法典 / 条例 / 解释 / 司法解释"结尾的连续中文。
     *
     * <p>末尾的负向断言用于排除"法院 / 法官 / 法定 / 法律 / 法规 / 法人 / 法学 / 法医 /
     * 法案 / 法条 / 法则 / 法制 / 法治 / 法纪 / 法师 / 法术 / 法式 / 法令 / 法门 / 法网 /
     * 办法 / 方法 / 法理 / 法典（拆字场景）"，避免把普通词当成法律名。</p>
     *
     * <p>【第五轮】"法"前再加负向后行断言 (?&lt;![违合非不司])，排除"违法 / 合法 / 非法 /
     * 不法 / 司法"这类把"法"当词素的动宾或形容词短语——旧版本会把
     * "个人信息被违法收集使用"误抽成法名"个人信息被违法"。</p>
     */
    private static final Pattern QUERY_LAW_BARE = Pattern.compile(
            "([\\u4e00-\\u9fa5]{2,20}?(?:司法解释|条例|解释|法典|(?<![违合非不司])法))"
                    + "(?![院官庭定律人学医案条则制治纪师术式令子门网办方理典])");
    /** 裸法名候选里出现口语虚词或"法律/法规"这类通名时，判定不是法律名 */
    private static final Pattern LAW_NAME_NOISE = Pattern.compile(
            "吗|呢|吧|我|你|他|她|们|能|还|可以|应该|是否|如果|这个|那个|哪些|哪个"
                    + "|如何|为何|怎么|怎样|请|问|觉得|认为|有没有|请求|麻烦|帮我|法律|法规");

    /** 精确匹配加权重排的权重 */
    private static final double ARTICLE_HIT_BONUS = 0.20;
    private static final double LAW_NAME_HIT_BONUS = 0.10;
    /** 扩召回上限，避免一次拉太多低分项 */
    private static final int MAX_FETCH_K = 30;
    /** 扩召回倍数：fetchK = min(max(topK, topK * EXPAND_FACTOR), MAX_FETCH_K) */
    private static final int EXPAND_FACTOR = 6;

    // ==================== 第六轮：查询-法名字面重合加权 ====================

    /**
     * 【第六轮·修正】参与重合匹配的最短公共子串长度，从 2 提到 3。
     *
     * <p>2 字重合太易命中（"合同 / 买卖 / 保险 / 交通 / 事故"两字就能加分），
     * 会把大量包含通用词的噪声法条一起抬上来——实测"合同"两字就能让
     * 《劳动合同法》压过民法典合同编，"保险"两字让交强险条例压过
     * 道路交通事故司法解释。专有领域词（人身损害 / 个人信息 / 物业服务 /
     * 消费者权益 / 民间借贷 / 强制执行）至少 3 字，设为 3 可过滤掉所有 2 字通用词。</p>
     */
    private static final int MIN_OVERLAP_LEN = 3;
    /** 每个重合字符的加权值，从 0.02 降到 0.01 */
    private static final double OVERLAP_BONUS_PER_CHAR = 0.01;
    /** 重合加权上限，从 0.08 降到 0.04；RRF 相邻名次差约 0.016，0.04 足够跨 2-3 名 */
    private static final double MAX_OVERLAP_BONUS = 0.04;
    /** 法名超出该长度后，重合的信噪比下降，按字符扣减加权 */
    private static final int OVERLAP_LEN_BASE = 12;
    /** 每个超出基准的法名字符扣减的加权 */
    private static final double OVERLAP_LEN_PENALTY = 0.001;
    /**
     * 参与重合匹配前先从文本里剔除的通用词。
     *
     * <p>【第六轮·修正】补全 2 字业务通用词：合同 / 买卖 / 交通 / 事故 / 保险 /
     * 工资 / 劳动 / 法院 / 案件 / 民事 / 刑事 / 最高 / 人民 / 审理 / 适用
     * ——这些词跨数十部法律，计入重合只会抬噪声。保留的是 3 字以上的领域专有词：
     * 人身损害 / 个人信息 / 物业 / 消费者权益 / 民间借贷 / 财产保全 /
     * 强制执行 / 执行异议 / 行政复议 / 行政诉讼 / 知识产权 / 商品房 / 惩罚性赔偿。</p>
     */
    private static final Pattern OVERLAP_STOPWORDS = Pattern.compile(
            "赔偿|责任|纠纷|法律|法规|规定|办法|条例|问题|哪些|哪个|多久|怎么|怎样|如何|什么"
                    + "|是否|可以|应该|应当|一般|多少|期限|主张|承担|包括|执行|请求|提起|要求"
                    + "|能否|进行|相关|起诉|以及|或者|还是|没有|合同|买卖|交通|事故|保险|工资"
                    + "|劳动|法院|案件|民事|刑事|最高|人民|审理|适用|若干|决定|修改|条例"
                    + "|中华人民共和国|最高人民法院|最高人民检察院");

    /**
     * 根据问题检索相关法条
     */
    public List<RetrievedClause> searchClauses(String query, int topK, Double minScore) {
        long tSearch = System.currentTimeMillis();
        // 【一致性修复】恢复入参 minScore 生效：此前写死 0f，令合同审查传入的 0.3 阈值被忽略，
        // 低分候选照样进入排序，边界项互相挤位，同一合同两次检索结果可能漂移。
        double floor = (minScore != null) ? minScore : 0.4;

        String articleNo = extractArticleNo(query);
        String rawLawName = extractLawName(query);

        // 条号 / 法名仍然用于后面的精确匹配重排，不再用来决定是否扩池
        boolean broadMode = articleNo != null || rawLawName != null;

        // 【第五轮·核心改动】扩池对所有查询生效：
        // 旧写法 fetchK = broadMode ? min(topK*6, 30) : topK，
        // 让"人身损害赔偿…怎么计算"这类无条号无法名的提问只召回 5 条，
        // RRF 融合前候选池就太小，靠后但在另一路靠前的切片根本没机会进来。
        int fetchK = Math.min(Math.max(topK, topK * EXPAND_FACTOR), MAX_FETCH_K);
        double searchFloor = broadMode ? Math.max(floor - 0.15, 0.2) : floor;

        Embedding emb = embeddingModel.embed(query).content();
        MilvusV2EmbeddingSearchRequest req = MilvusV2EmbeddingSearchRequest.milvusBuilder()
                .queryEmbedding(emb)        // 稠密向量，走向量路
                .query(query)               // 原始文本，走 BM25 路
                .maxResults(fetchK)
                .minScore(searchFloor)
                .build();

        EmbeddingSearchResult<TextSegment> result = contractStore.search(req);

        List<RetrievedClause> clauses = result.matches().stream()
                .map(m -> {
                    Metadata meta = m.embedded().metadata();
                    return new RetrievedClause(
                            m.embedded().text(),
                            meta.getString("lawName"),
                            meta.getString("articleNo"),
                            meta.getString("chapter"),
                            meta.getString("sourceUrl"),
                            m.score(),
                            meta.getString("docType"),
                            meta.getString("effectiveDate"),
                            meta.getString("effectiveDateType"),
                            meta.getString("validityStatus"),
                            meta.getString("documentType"),
                            meta.getString("practiceArea")
                    );
                })
                .toList();

        // 回标校验：粗抽的法名必须能在召回候选的 lawName 里找到，否则视为误抽
        String lawName = verifyLawName(rawLawName, articleNo, clauses);
        // 只有查询带条号或经校验的法名时才启用精确匹配重排
        boolean exactMode = articleNo != null || lawName != null;

        log.info("法务检索: query={}, topK={}, fetchK={}, exactMode={}, articleNo={}, lawName={}",
                query, topK, fetchK, exactMode, articleNo, lawName);

        // 【第六轮】不再区分精确 / 非精确：非精确查询也按"查询-法名字面重合"重排，
        // 精确查询在此基础上再叠加条号 / 法名命中权重。
        // 重合度全为 0 时 boost 退化为原始 score，等价于原序（sorted 稳定）。
        List<RetrievedClause> ranked = clauses.stream()
                .sorted(Comparator.comparingDouble(
                        (RetrievedClause c) -> boost(c, query, articleNo, lawName)).reversed())
                .limit(topK)
                .toList();

        if (log.isDebugEnabled()) {
            for (RetrievedClause c : ranked) {
                log.debug("重排后: {} {} score={} overlap={} boosted={}",
                        c.getLawName(), c.getArticleNo(), c.getScore(),
                        overlapBonus(query, c.getLawName()), boost(c, query, articleNo, lawName));
            }
        }
        // 【全链路追溯】向量检索环节：候选数、命中数、逐条明细（限 12 条），用于定位 topK 截断抖动
        ReviewTrace.span("检索·向量", tSearch, "query", query, "topK", topK, "fetchK", fetchK,
                "exactMode", exactMode, "candidates", clauses.size(), "hits", ranked.size(),
                "refs", refBrief(ranked));
        return ranked;
    }

    /** 追溯辅助：把重排结果拼成“法名 条号(分数)”短串（限 12 条）。 */
    private static String refBrief(List<RetrievedClause> list) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (RetrievedClause c : list) {
            if (c == null) {
                continue;
            }
            if (n >= 12) {
                sb.append("|…");
                break;
            }
            if (n > 0) {
                sb.append("|");
            }
            sb.append(c.getLawName() == null ? "" : c.getLawName())
                    .append(" ").append(c.getArticleNo() == null ? "" : c.getArticleNo())
                    .append("(").append(String.format("%.3f", c.getScore())).append(")");
            n++;
        }
        return sb.toString();
    }

    /**
     * 综合加权：查询-法名字面重合（第六轮，所有查询生效）
     * + 命中查询里的条号 +0.20 + 命中法名 +0.10（精确模式）。
     */
    private double boost(RetrievedClause c, String query, String articleNo, String lawName) {
        double s = c.getScore() + overlapBonus(query, c.getLawName());
        if (articleNo != null && articleNo.equals(c.getArticleNo())) {
            s += ARTICLE_HIT_BONUS;
        }
        if (lawName != null && c.getLawName() != null
                && (c.getLawName().contains(lawName) || lawName.contains(c.getLawName()))) {
            s += LAW_NAME_HIT_BONUS;
        }
        return s;
    }

    /**
     * 查询与法名的字面重合加权：取二者剔除通用词后的最长公共子串长度，
     * 按 {@link #OVERLAP_BONUS_PER_CHAR} 线性加权，上限 {@link #MAX_OVERLAP_BONUS}。
     */
    private double overlapBonus(String query, String lawName) {
        if (query == null || lawName == null) {
            return 0;
        }
        String q = OVERLAP_STOPWORDS.matcher(query).replaceAll("");
        String n = OVERLAP_STOPWORDS.matcher(lawName).replaceAll("");
        if (q.isEmpty() || n.isEmpty()) {
            return 0;
        }
        int len = longestCommonSubstring(q, n);
        if (len < MIN_OVERLAP_LEN) {
            return 0;
        }
        double bonus = Math.min(len * OVERLAP_BONUS_PER_CHAR, MAX_OVERLAP_BONUS);
        // 法名越长，几个字的重合越说明不了什么：按超出基准的长度扣减，避免
        // "…城镇房屋租赁合同纠纷…解释"仅凭含"租赁合同"就压过"住房租赁条例"。
        bonus -= OVERLAP_LEN_PENALTY * Math.max(0, n.length() - OVERLAP_LEN_BASE);
        return Math.max(0, bonus);
    }

    /** 最长公共子串长度（滚动数组 DP；query、法名都很短，单次开销可忽略） */
    private int longestCommonSubstring(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        int best = 0;
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                if (a.charAt(i - 1) == b.charAt(j - 1)) {
                    cur[j] = prev[j - 1] + 1;
                    best = Math.max(best, cur[j]);
                } else {
                    cur[j] = 0;
                }
            }
            int[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        return best;
    }

    /** 抽取查询里的条号，如"刑事诉讼法 第二百九十一条" -> "第二百九十一条" */
    private String extractArticleNo(String query) {
        if (query == null) {
            return null;
        }
        Matcher m = QUERY_ARTICLE.matcher(query);
        return m.find() ? m.group() : null;
    }

    /**
     * 抽取查询里的法名：优先取书名号内，其次取以"法 / 法典 / 条例 / 解释"结尾的连续中文。
     *
     * <p>裸法名会逐个尝试匹配，跳过含口语虚词的候选（如"还能到法"），
     * 全部不合格时返回 null，交由回标校验兜底。</p>
     */
    private String extractLawName(String query) {
        if (query == null) {
            return null;
        }
        Matcher book = QUERY_LAW_BOOK.matcher(query);
        if (book.find()) {
            return book.group(1).trim();
        }
        Matcher bare = QUERY_LAW_BARE.matcher(query);
        while (bare.find()) {
            String candidate = bare.group(1).trim();
            if (candidate.length() >= 2 && !LAW_NAME_NOISE.matcher(candidate).find()) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 回标校验：粗抽的法名必须能与召回候选切片的 lawName 互相包含，否则判定为误抽。
     *
     * <p>裸法名正则从最左起步，容易把前缀动词一起吃进来（"根据劳动合同法"），
     * 因此校验失败时再逐字去掉前缀重试；仍失败则丢弃，避免用错误法名参与加权重排。</p>
     */
    private String verifyLawName(String raw, String articleNo, List<RetrievedClause> clauses) {
        if (raw == null) {
            return null;
        }
        // 召回为空时无候选可校验：仅在带条号的情况下保留，避免纯误抽被采信
        if (clauses.isEmpty()) {
            return articleNo != null ? raw : null;
        }
        if (hitsAnyClause(raw, clauses)) {
            return raw;
        }
        for (int i = 1; i <= 3 && i < raw.length() - 1; i++) {
            String trimmed = raw.substring(i);
            if (hitsAnyClause(trimmed, clauses)) {
                return trimmed;
            }
        }
        return null;
    }

    /** 法名与召回候选切片的 lawName 是否存在包含关系 */
    private boolean hitsAnyClause(String name, List<RetrievedClause> clauses) {
        if (name == null || name.length() < 2) {
            return false;
        }
        for (RetrievedClause c : clauses) {
            String ln = c.getLawName();
            if (ln == null || ln.isBlank()) {
                continue;
            }
            if (ln.contains(name) || name.contains(ln)) {
                return true;
            }
        }
        return false;
    }
}
