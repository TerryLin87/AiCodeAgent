package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.RiskItem;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Repository
public interface RiskItemRepository extends JpaRepository<RiskItem, Long> {

    /**
     * 按审查记录查风险项，按 高→中→低 排序。
     *
     * <p>不能直接用 {@code OrderByRiskLevelAsc}：数据库里字符串序是 HIGH &lt; LOW &lt; MEDIUM，
     * 会把低风险排在风险等级更高之前。这里用 CASE 显式定义业务优先级。</p>
     */
    @Query("select r from RiskItem r where r.contractId = :contractId "
            + "order by case r.riskLevel "
            + "when 'HIGH' then 0 when 'MEDIUM' then 1 when 'LOW' then 2 else 3 end, r.id asc")
    List<RiskItem> findByContractIdOrdered(@Param("contractId") Long contractId);

    /** 按审查记录查风险项（旧接口，保留兼容；排序请用 {@link #findByContractIdOrdered}） */
    List<RiskItem> findByContractIdOrderByRiskLevelAscIdAsc(Long contractId);

    /** 按合同文件名查（同一文件多次审查全部返回，最新在前） */
    List<RiskItem> findByFilePathOrderByCreateTimeDesc(String filePath);

    /**
     * 全局待复核收件箱：跨合同汇总 PENDING 风险（历史 null 状态视为 PENDING）。
     *
     * <p>排序：风险等级 高→中→低，同级按审查时间倒序（新检出的先处理）。
     * level 为 null 时不按等级过滤。</p>
     */
    @Query("select r from RiskItem r "
            + "where r.tenantId = :tenantId "
            + "and (r.reviewStatus is null or r.reviewStatus = 'PENDING') "
            + "and (:level is null or r.riskLevel = :level) "
            + "order by case r.riskLevel "
            + "when 'HIGH' then 0 when 'MEDIUM' then 1 when 'LOW' then 2 else 3 end, "
            + "r.createTime desc, r.id desc")
    Page<RiskItem> findPendingInbox(@Param("tenantId") String tenantId,
                                    @Param("level") String level, Pageable pageable);

    /** 待复核总量（level 为 null 时统计全部，否则统计该等级）。 */
    @Query("select count(r) from RiskItem r "
            + "where r.tenantId = :tenantId "
            + "and (r.reviewStatus is null or r.reviewStatus = 'PENDING') "
            + "and (:level is null or r.riskLevel = :level)")
    long countPending(@Param("tenantId") String tenantId, @Param("level") String level);

    /** 统计某次审查的风险条数 */
    long countByContractId(Long contractId);

    long countByTenantId(String tenantId);

    /** 全量待复核数（历史 null 状态按 PENDING 计）。 */
    @Query("select count(r) from RiskItem r "
            + "where r.tenantId = :tenantId "
            + "and (r.reviewStatus is null or r.reviewStatus = 'PENDING')")
    long countAllPending(@Param("tenantId") String tenantId);

    /** 按复核状态计数。 */
    @Query("select count(r) from RiskItem r where r.tenantId = :tenantId and r.reviewStatus = :status")
    long countByTenantIdAndReviewStatus(@Param("tenantId") String tenantId,
                                        @Param("status") String status);

    /** 标记为误报的总数。 */
    @Query("select count(r) from RiskItem r where r.tenantId = :tenantId and r.falsePositive = true")
    long countFalsePositiveByTenantId(@Param("tenantId") String tenantId);

    /**
     * 质量统计按风险等级聚合：总数、已采纳、已忽略、误报。
     * 返回列：riskLevel, total, accepted, ignored, falsePositive
     */
    @Query("select r.riskLevel, count(r), "
            + "sum(case when r.reviewStatus = 'ACCEPTED' then 1 else 0 end), "
            + "sum(case when r.reviewStatus = 'IGNORED' then 1 else 0 end), "
            + "sum(case when r.falsePositive = true then 1 else 0 end) "
            + "from RiskItem r where r.tenantId = :tenantId group by r.riskLevel")
    List<Object[]> qualityByLevel(@Param("tenantId") String tenantId);

    /** 按审查记录删除（重新审查时清理旧数据） */
    void deleteByContractId(Long contractId);
}
