package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.data.entity.law.RiskItem;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.jpa.law.RiskItemRepository;
import com.zlh.aiagent.utils.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 风险项复核服务：把 AI 检出的风险项交给律师做“采纳 / 忽略”处置。
 *
 * <p>定位：审查流水线只负责“检出”，本服务负责“处置闭环”。所有状态变更都要求
 * 复核人（律所审计需要），批量操作必须校验风险项归属，防止跨合同误改。</p>
 *
 * <p>状态机：{@code PENDING → ACCEPTED / IGNORED}，也允许重新打回 {@code PENDING}
 * 重开复核；回到 PENDING 时清空复核时间。</p>
 */
@Slf4j
@Service
public class RiskReviewService {

    /** 合法复核状态集合。 */
    private static final Set<String> STATUSES = Set.of(
            RiskItem.STATUS_PENDING, RiskItem.STATUS_ACCEPTED, RiskItem.STATUS_IGNORED);

    @Autowired
    private RiskItemRepository riskItemRepository;

    @Autowired
    private ContractInfoRepository contractInfoRepository;

    /**
     * 单条复核：更新状态、复核人、复核意见。
     *
     * @throws IllegalArgumentException 状态非法 / 复核人为空
     * @throws NoSuchElementException   风险项不存在
     */
    public RiskItem review(Long riskId, String status, String reviewer, String comment) {
        return review(riskId, status, reviewer, comment, null);
    }

    public RiskItem review(Long riskId, String status, String reviewer, String comment,
                           Boolean falsePositive) {
        if (riskId == null) {
            throw new IllegalArgumentException("riskId 不能为空");
        }
        String normalized = normalizeStatus(status);
        RiskItem item = riskItemRepository.findById(riskId)
                .orElseThrow(() -> new NoSuchElementException("风险项不存在: " + riskId));
        ensureTenant(item);
        apply(item, normalized, reviewer, comment, falsePositive);
        riskItemRepository.save(item);
        log.info("[风险复核] riskId={}, contractId={}, status={}, reviewer={}",
                riskId, item.getContractId(), normalized, item.getReviewer());
        return item;
    }

    /**
     * 批量复核：一次处置同一审查记录下的多条风险。
     *
     * <p>先校验全部 id 都存在且属于该合同，再统一保存——避免“部分成功”导致
     * 台账进度与律师操作不一致。</p>
     */
    public List<RiskItem> reviewBatch(Long contractId, List<Long> riskIds,
                                      String status, String reviewer, String comment) {
        return reviewBatch(contractId, riskIds, status, reviewer, comment, null);
    }

    public List<RiskItem> reviewBatch(Long contractId, List<Long> riskIds,
                                      String status, String reviewer, String comment,
                                      Boolean falsePositive) {
        if (contractId == null) {
            throw new IllegalArgumentException("contractId 不能为空");
        }
        if (riskIds == null || riskIds.isEmpty()) {
            throw new IllegalArgumentException("riskIds 不能为空");
        }
        String normalized = normalizeStatus(status);
        List<Long> distinctIds = List.copyOf(new LinkedHashSet<>(riskIds));
        List<RiskItem> items = riskItemRepository.findAllById(distinctIds);
        if (items.size() != distinctIds.size()) {
            throw new NoSuchElementException("存在无效的风险项 id");
        }
        for (RiskItem item : items) {
            ensureTenant(item);
            if (!Objects.equals(item.getContractId(), contractId)) {
                throw new IllegalArgumentException(
                        "风险项不属于该审查记录: riskId=" + item.getId()
                                + ", expectedContractId=" + contractId);
            }
        }
        for (RiskItem item : items) {
            apply(item, normalized, reviewer, comment, falsePositive);
        }
        riskItemRepository.saveAll(items);
        log.info("[风险复核·批量] contractId={}, status={}, count={}, reviewer={}",
                contractId, normalized, items.size(), normalizeReviewer(reviewer));
        return items;
    }

    /** 复核进度汇总：总数、待复核、已采纳、已忽略、完成百分比。 */
    public Map<String, Object> summarize(List<RiskItem> risks) {
        long total = risks == null ? 0 : risks.size();
        long pending = 0;
        long accepted = 0;
        long ignored = 0;
        if (risks != null) {
            for (RiskItem r : risks) {
                switch (statusOf(r)) {
                    case RiskItem.STATUS_ACCEPTED -> accepted++;
                    case RiskItem.STATUS_IGNORED -> ignored++;
                    default -> pending++;
                }
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", total);
        m.put("pending", pending);
        m.put("accepted", accepted);
        m.put("ignored", ignored);
        // 复核完成度：已处置（采纳+忽略）/ 总数，保留一位小数
        double progress = total == 0 ? 0.0 : (accepted + ignored) * 100.0 / total;
        m.put("progressPercent", Math.round(progress * 10.0) / 10.0);
        return m;
    }

    /**
     * 全局待复核收件箱：跨合同汇总 PENDING 风险，按 高→中→低、最新审查优先 排序。
     *
     * <p>风险项只存 contractId，收件箱需要展示甲乙方与审查时间，这里按页内 id
     * 批量补齐合同信息，避免逐条查库（N+1）。</p>
     */
    public Map<String, Object> pendingInbox(int page, int size, String riskLevel) {
        int safePage = Math.max(0, page - 1);
        int safeSize = Math.min(Math.max(1, size), 100);
        String level = (riskLevel == null || riskLevel.isBlank())
                ? null : riskLevel.trim().toUpperCase(Locale.ROOT);
        String tenant = TenantContext.current();

        Page<RiskItem> p = riskItemRepository.findPendingInbox(
                tenant, level, PageRequest.of(safePage, safeSize));

        // 批量补齐合同摘要，避免 N+1 查询
        Set<Long> contractIds = p.getContent().stream()
                .map(RiskItem::getContractId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, ContractInfo> contractMap = contractIds.isEmpty()
                ? Map.of()
                : contractInfoRepository.findAllById(contractIds).stream()
                        .collect(Collectors.toMap(ContractInfo::getId, c -> c, (a, b) -> a));

        List<Map<String, Object>> items = new ArrayList<>(p.getContent().size());
        for (RiskItem risk : p.getContent()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("risk", risk);
            ContractInfo contract = contractMap.get(risk.getContractId());
            if (contract != null) {
                Map<String, Object> brief = new LinkedHashMap<>();
                brief.put("contractId", contract.getId());
                brief.put("filePath", contract.getFilePath());
                brief.put("partyA", contract.getPartyA());
                brief.put("partyB", contract.getPartyB());
                brief.put("reviewTime", contract.getReviewTime());
                brief.put("reportFileName", contract.getReportFileName());
                item.put("contract", brief);
            }
            items.add(item);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", p.getTotalElements());
        m.put("page", safePage + 1);
        m.put("size", safeSize);
        m.put("totalPages", p.getTotalPages());
        m.put("filterRiskLevel", level);
        m.put("stats", pendingStats());
        m.put("list", items);
        return m;
    }

    /** 待复核总量与分级统计（收件箱角标 / 首页看板用）。 */
    public Map<String, Object> pendingStats() {
        String tenant = TenantContext.current();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", riskItemRepository.countPending(tenant, null));
        m.put("high", riskItemRepository.countPending(tenant, "HIGH"));
        m.put("medium", riskItemRepository.countPending(tenant, "MEDIUM"));
        m.put("low", riskItemRepository.countPending(tenant, "LOW"));
        return m;
    }

    /** 读取风险项状态：历史数据为 null 时按 PENDING 处理。 */
    public static String statusOf(RiskItem item) {
        String s = item == null ? null : item.getReviewStatus();
        if (s == null || s.isBlank()) {
            return RiskItem.STATUS_PENDING;
        }
        return s.trim().toUpperCase(Locale.ROOT);
    }

    /** 状态值归一化 + 合法性校验。 */
    public String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            throw new IllegalArgumentException("status 不能为空");
        }
        String s = status.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(s)) {
            throw new IllegalArgumentException("status 仅支持 PENDING / ACCEPTED / IGNORED");
        }
        return s;
    }

    /**
     * 审查质量统计：以律师复核反馈为基准，计算误报率与复核准确率。
     *
     * <p>口径：只有标记为误报的忽略才计入误报；未标记误报的忽略视为“风险存在但
     * 业务上可接受”，仍属于 AI 检出的真实风险。这样不会把业务妥协误算成模型错误。</p>
     */
    public Map<String, Object> qualityStats() {
        String tenant = TenantContext.current();
        long total = riskItemRepository.countByTenantId(tenant);
        long pending = riskItemRepository.countAllPending(tenant);
        long accepted = riskItemRepository.countByTenantIdAndReviewStatus(tenant, RiskItem.STATUS_ACCEPTED);
        long ignored = riskItemRepository.countByTenantIdAndReviewStatus(tenant, RiskItem.STATUS_IGNORED);
        long falsePositive = riskItemRepository.countFalsePositiveByTenantId(tenant);
        long ignoredBusiness = Math.max(0, ignored - falsePositive);
        long reviewed = accepted + ignored;
        long truePositive = accepted + ignoredBusiness;

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", total);
        m.put("pending", pending);
        m.put("reviewed", reviewed);
        m.put("accepted", accepted);
        m.put("ignored", ignored);
        m.put("ignoredBusiness", ignoredBusiness);
        m.put("falsePositive", falsePositive);
        m.put("truePositive", truePositive);
        m.put("reviewCoveragePercent", percent(reviewed, total));
        m.put("precisionPercent", percent(truePositive, reviewed));
        m.put("falsePositiveRatePercent", percent(falsePositive, reviewed));
        m.put("byLevel", qualityByLevel(tenant));
        m.put("definition", "误报率=标记误报/已复核；准确率=(已采纳+业务可接受)/已复核；覆盖率=已复核/全部风险");
        return m;
    }

    private List<Map<String, Object>> qualityByLevel(String tenant) {
        Map<String, Object[]> rows = new LinkedHashMap<>();
        for (Object[] row : riskItemRepository.qualityByLevel(tenant)) {
            String level = row[0] == null ? "UNKNOWN" : String.valueOf(row[0]);
            rows.put(level, row);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String level : List.of("HIGH", "MEDIUM", "LOW", "UNKNOWN")) {
            Object[] row = rows.get(level);
            long total = row == null ? 0 : number(row[1]);
            long accepted = row == null ? 0 : number(row[2]);
            long ignored = row == null ? 0 : number(row[3]);
            long fp = row == null ? 0 : number(row[4]);
            long reviewed = accepted + ignored;
            long truePositive = accepted + Math.max(0, ignored - fp);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("level", level);
            item.put("total", total);
            item.put("reviewed", reviewed);
            item.put("accepted", accepted);
            item.put("ignored", ignored);
            item.put("falsePositive", fp);
            item.put("precisionPercent", percent(truePositive, reviewed));
            item.put("falsePositiveRatePercent", percent(fp, reviewed));
            out.add(item);
        }
        return out;
    }

    private static long number(Object o) {
        return o == null ? 0L : ((Number) o).longValue();
    }

    private static double percent(long numerator, long denominator) {
        if (denominator <= 0) {
            return 0.0;
        }
        return Math.round(numerator * 1000.0 / denominator) / 10.0;
    }

    private void ensureTenant(RiskItem item) {
        if (!TenantContext.current().equals(item.getTenantId())) {
            throw new NoSuchElementException("风险项不存在: " + item.getId());
        }
    }

    private void apply(RiskItem item, String status, String reviewer, String comment,
                       Boolean falsePositive) {
        String normalizedReviewer = normalizeReviewer(reviewer);
        if (!RiskItem.STATUS_PENDING.equals(status) && normalizedReviewer == null) {
            // 律所审计要求：采纳/忽略必须可追溯到人
            throw new IllegalArgumentException("复核人不能为空");
        }
        item.setReviewStatus(status);
        item.setReviewer(normalizedReviewer);
        item.setReviewComment(trimToNull(comment));
        item.setReviewTime(RiskItem.STATUS_PENDING.equals(status) ? null : LocalDateTime.now());
        item.setFalsePositive(RiskItem.STATUS_IGNORED.equals(status)
                && Boolean.TRUE.equals(falsePositive));
    }

    private static String normalizeReviewer(String reviewer) {
        return trimToNull(reviewer);
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
