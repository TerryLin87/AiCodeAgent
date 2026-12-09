package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.RiskItem;
import com.zlh.aiagent.jpa.law.RiskItemRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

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

    /**
     * 单条复核：更新状态、复核人、复核意见。
     *
     * @throws IllegalArgumentException 状态非法 / 复核人为空
     * @throws NoSuchElementException   风险项不存在
     */
    public RiskItem review(Long riskId, String status, String reviewer, String comment) {
        if (riskId == null) {
            throw new IllegalArgumentException("riskId 不能为空");
        }
        String normalized = normalizeStatus(status);
        RiskItem item = riskItemRepository.findById(riskId)
                .orElseThrow(() -> new NoSuchElementException("风险项不存在: " + riskId));
        apply(item, normalized, reviewer, comment);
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
            if (!Objects.equals(item.getContractId(), contractId)) {
                throw new IllegalArgumentException(
                        "风险项不属于该审查记录: riskId=" + item.getId()
                                + ", expectedContractId=" + contractId);
            }
        }
        for (RiskItem item : items) {
            apply(item, normalized, reviewer, comment);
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

    private void apply(RiskItem item, String status, String reviewer, String comment) {
        String normalizedReviewer = normalizeReviewer(reviewer);
        if (!RiskItem.STATUS_PENDING.equals(status) && normalizedReviewer == null) {
            // 律所审计要求：采纳/忽略必须可追溯到人
            throw new IllegalArgumentException("复核人不能为空");
        }
        item.setReviewStatus(status);
        item.setReviewer(normalizedReviewer);
        item.setReviewComment(trimToNull(comment));
        item.setReviewTime(RiskItem.STATUS_PENDING.equals(status) ? null : LocalDateTime.now());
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
