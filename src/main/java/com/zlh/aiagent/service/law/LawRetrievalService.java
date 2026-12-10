package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.law.LawQuery;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.instances.ILawDataSource;
import com.zlh.aiagent.utils.MdcContext;
import com.zlh.aiagent.utils.ReviewTrace;
import com.zlh.aiagent.utils.TraceRefs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 法务检索服务（多数据源聚合器）。
 *
 * <p>【历史沿革】本类最初直接从 Milvus 读 {@code law_case_kb}，依次做过五轮检索升级：
 * 透传效力元数据、条号 / 法名扩召回、扩池解耦、法名正则收紧、查询-法名字面重合加权。
 * 这些重排逻辑原样保留在下面的私有方法里。</p>
 *
 * <p>【第七轮·数据源抽象】把"召回"与"重排"拆开：</p>
 * <ol>
 *   <li>召回交给 {@link ILawDataSource} 的实现——本地 Milvus 向量库
 *       （{@code LocalMilvusLawSource}）、华宇元典（{@code YuandianLawSource}）、
 *       北大法宝（{@code PkulawLawSource}）；</li>
 *   <li>本类只负责：抽条号 / 法名 → 逐源召回（单源失败降级） → 回标校验法名 →
 *       统一加权重排 → 截回 topK；</li>
 *   <li>当只启用本地数据源时，召回参数（fetchK、searchFloor）与返回顺序
 *       与改造前完全一致，评测基线不受影响。</li>
 * </ol>
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class LawRetrievalService {

    /** 所有已注册的数据源：本地向量库始终在内，元典 / 法宝按配置条件装配。 */
    @Autowired(required = false)
    private List<ILawDataSource> lawDataSources;

    /** Cross-Encoder 精排（可选）：enabled=true 时才装配，默认 null 保持纯本地排序。 */
    @Autowired(required = false)
    private LawRerankService lawRerankService;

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
     * 根据问题检索相关法条（聚合所有已启用数据源后统一重排）。
     */
    public List<RetrievedClause> searchClauses(String query, int topK, Double minScore) {
        // 多源召回前对齐 traceId：合同审查链路的前置 span 可能清空 MDC，
        // 这里补一次，使“法务检索”日志与后续聚合落盘用同一个 traceId
        MdcContext.ensure();
        long tSearch = System.currentTimeMillis();
        // 恢复入参 minScore 生效：此前写死 0f，令合同审查传入的 0.3 阈值被忽略，
        // 低分候选照样进入排序，边界项互相挤位，同一合同两次检索结果可能漂移。
        double floor = (minScore != null) ? minScore : 0.4;

        String articleNo = extractArticleNo(query);
        String rawLawName = extractLawName(query);
        // 条号 / 法名用于后面的精确匹配重排，也用于告诉本地源放宽分数下限
        boolean broadMode = articleNo != null || rawLawName != null;

        List<ILawDataSource> sources = (lawDataSources == null) ? List.of() : lawDataSources;

        LawQuery lawQuery = LawQuery.builder()
                .keyword(query)
                .articleNo(articleNo)
                .lawName(rawLawName)
                .topK(topK)
                .minScore(floor)
                .broadSearch(broadMode)
                .build();

        // 逐源召回：任何单源异常都被降级处理，不影响其他源与主链路
        List<RetrievedClause> candidates = new ArrayList<>();
        for (ILawDataSource src : sources) {
            if (src == null || !src.enabled()) {
                continue;
            }
            try {
                List<RetrievedClause> part = src.search(lawQuery);
                if (part != null && !part.isEmpty()) {
                    candidates.addAll(part);
                    log.debug("数据源 {} 召回 {} 条", src.name(), part.size());
                }
            } catch (Exception e) {
                log.warn("数据源 {} 检索失败，已降级: {}", src.name(), e.getMessage());
                ReviewTrace.error("检索·源失败", e, "source", src.name(), "query", query);
            }
        }

        // 去重：同一法条可能因重复入库或多源召回出现多次，重复占位会挤压其他候选
        candidates = dedupe(candidates);

        // 回标校验：粗抽的法名必须能在召回候选的 lawName 里找到，否则视为误抽
        String lawName = verifyLawName(rawLawName, articleNo, candidates);
        // 只有查询带条号或经校验的法名时才启用精确匹配重排
        boolean exactMode = articleNo != null || lawName != null;

        log.info("法务检索: query={}, topK={}, sources={}, candidates={}, exactMode={}, articleNo={}, lawName={}",
                query, topK, sources.size(), candidates.size(), exactMode, articleNo, lawName);

        // 不再区分精确 / 非精确：非精确查询也按"查询-法名字面重合"重排，
        // 精确查询在此基础上再叠加条号 / 法名命中权重。
        // 重合度全为 0 时 boost 退化为原始 score，等价于原序（sorted 稳定）。
        Comparator<RetrievedClause> byBoost = Comparator.comparingDouble(
                (RetrievedClause c) -> boost(c, query, articleNo, lawName)).reversed();

        List<RetrievedClause> ranked;
        if (lawRerankService != null) {
            // 精排需要比 topK 更宽的候选池：先按本地加权排序取池，再由 Cross-Encoder 重排
            List<RetrievedClause> pool = candidates.stream()
                    .sorted(byBoost)
                    .limit(lawRerankService.poolSize(topK, candidates.size()))
                    .toList();
            ranked = lawRerankService.rerank(query, pool, topK);
        } else {
            ranked = candidates.stream()
                    .sorted(byBoost)
                    .limit(topK)
                    .toList();
        }

        if (log.isDebugEnabled()) {
            for (RetrievedClause c : ranked) {
                log.debug("重排后: {} {} score={} overlap={} boosted={}",
                        c.getLawName(), c.getArticleNo(), c.getScore(),
                        overlapBonus(query, c.getLawName()), boost(c, query, articleNo, lawName));
            }
        }
        // 【全链路追溯】检索环节：数据源数、候选数、命中数、逐条明细（限 12 条），用于定位截断抖动
        ReviewTrace.span("检索·聚合", tSearch, "query", query, "topK", topK, "sources", sources.size(),
                "candidates", candidates.size(), "hits", ranked.size(),
                "exactMode", exactMode, "refs", TraceRefs.refBrief(ranked));
        return ranked;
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
    /** 按「法名 + 条号 + 内容哈希」去重，保留分数最高的一条；顺序保持首次出现顺序。 */
    static List<RetrievedClause> dedupe(List<RetrievedClause> candidates) {
        if (candidates == null || candidates.size() <= 1) {
            return candidates;
        }
        Map<String, RetrievedClause> unique = new LinkedHashMap<>();
        for (RetrievedClause c : candidates) {
            if (c == null) {
                continue;
            }
            String law = c.getLawName() == null ? "" : c.getLawName();
            String article = c.getArticleNo() == null ? "" : c.getArticleNo();
            String content = c.getContent() == null ? "" : c.getContent();
            String key = law + "|" + article + "|" + content.hashCode();
            RetrievedClause prev = unique.get(key);
            if (prev == null || c.getScore() > prev.getScore()) {
                unique.put(key, c);
            }
        }
        return new ArrayList<>(unique.values());
    }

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
