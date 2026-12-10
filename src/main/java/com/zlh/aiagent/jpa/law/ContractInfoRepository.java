package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.ContractInfo;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface ContractInfoRepository extends JpaRepository<ContractInfo, Long> {

    // ==================== 1. 基础查询 ====================

    Optional<ContractInfo> findByIdAndTenantId(Long id, String tenantId);

    boolean existsByFilePathAndTenantId(String filePath, String tenantId);

    boolean existsByReportFileNameAndTenantId(String reportFileName, String tenantId);

    /** 按文件名查询（同一份合同多次审查会产生多条记录，按时间倒序） */
    List<ContractInfo> findByFilePathOrderByReviewTimeDesc(String filePath);

    List<ContractInfo> findByFilePathAndTenantIdOrderByReviewTimeDescIdDesc(String filePath, String tenantId);

    /** 按原始文件名查询全部历史版本（忽略 agentmcp 的随机前缀） */
    List<ContractInfo> findByOriginalFileNameOrderByReviewTimeDesc(String originalFileName);

    List<ContractInfo> findByOriginalFileNameAndTenantIdOrderByReviewTimeDescIdDesc(
            String originalFileName, String tenantId);

    /** 某案件下已关联的审查记录（最新在前） */
    List<ContractInfo> findByCaseIdOrderByReviewTimeDescIdDesc(Long caseId);

    List<ContractInfo> findByCaseIdAndTenantIdOrderByReviewTimeDescIdDesc(Long caseId, String tenantId);

    /** 按甲方名称查询（支持模糊匹配，比如搜“科技”能搜出“某某科技有限公司”） */
    List<ContractInfo> findByPartyAContaining(String partyA);

    /** 按乙方名称查询 */
    List<ContractInfo> findByPartyBContaining(String partyB);

    /** 按管辖法院/仲裁机构查询 */
    List<ContractInfo> findByJurisdictionContaining(String jurisdiction);

    /** 按甲方模糊匹配分页 */
    Page<ContractInfo> findByPartyAContaining(String partyA, Pageable pageable);

    /** 按乙方模糊匹配分页 */
    Page<ContractInfo> findByPartyBContaining(String partyB, Pageable pageable);

    /** 按管辖模糊匹配分页 */
    Page<ContractInfo> findByJurisdictionContaining(String jurisdiction, Pageable pageable);

    /** 按违约金比例模糊匹配分页 */
    Page<ContractInfo> findByPenaltyRateContaining(String penaltyRate, Pageable pageable);

    // ==================== 2. 统计分析（用于演示“数字化管理”） ====================

    long countByTenantId(String tenantId);

    /** 统计某段时间内审查的合同总数量 */
    long countByReviewTimeBetween(LocalDateTime start, LocalDateTime end);

    long countByTenantIdAndReviewTimeBetween(String tenantId, LocalDateTime start, LocalDateTime end);

    /** 统计某段时间内审查的合同总金额（SUM 聚合查询） */
    @Query("SELECT SUM(c.contractAmount) FROM ContractInfo c WHERE c.reviewTime BETWEEN :start AND :end")
    BigDecimal sumContractAmountByReviewTimeBetween(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("SELECT SUM(c.contractAmount) FROM ContractInfo c "
            + "WHERE c.tenantId = :tenantId AND c.reviewTime BETWEEN :start AND :end")
    BigDecimal sumContractAmountByTenantIdAndReviewTimeBetween(@Param("tenantId") String tenantId,
                                                               @Param("start") LocalDateTime start,
                                                               @Param("end") LocalDateTime end);

    /** 找出违约金比例包含特定关键词的合同（如：找出所有没有约定违约金的合同） */
    List<ContractInfo> findByPenaltyRateContaining(String penaltyRate);

    /** 找出管辖约定对甲方不利的合同（比如包含“被告住所地”的） */
    @Query("SELECT c FROM ContractInfo c WHERE c.jurisdiction LIKE %:keyword%")
    List<ContractInfo> findRiskyJurisdiction(@Param("keyword") String keyword);

    // ==================== 3. 排序与分页（用于前端列表展示） ====================

    /** 按合同金额降序分页查询（找出最大的几单合同） */
    Page<ContractInfo> findAllByOrderByContractAmountDesc(Pageable pageable);

    /** 按审查时间倒序分页查询（最新的合同排在最前） */
    Page<ContractInfo> findAllByOrderByReviewTimeDesc(Pageable pageable);

    // ==================== 4. 组合条件动态查询（复杂业务场景） ====================

    /**
     * 多条件组合查询（常用）：按甲方模糊匹配 + 金额大于某个值 + 时间范围
     */
    @Query("""
        SELECT c FROM ContractInfo c 
        WHERE (:partyA IS NULL OR c.partyA LIKE %:partyA%)
          AND (:minAmount IS NULL OR c.contractAmount >= :minAmount)
          AND (:startTime IS NULL OR c.reviewTime >= :startTime)
          AND (:endTime IS NULL OR c.reviewTime <= :endTime)
        ORDER BY c.reviewTime DESC
    """)
    List<ContractInfo> searchContracts(
            @Param("partyA") String partyA,
            @Param("minAmount") BigDecimal minAmount,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime
    );

    /** 多条件组合分页（甲方 + 乙方 + 金额 + 时间范围） */
    @Query("""
        SELECT c FROM ContractInfo c
        WHERE (:partyA IS NULL OR c.partyA LIKE %:partyA%)
          AND (:partyB IS NULL OR c.partyB LIKE %:partyB%)
          AND (:minAmount IS NULL OR c.contractAmount >= :minAmount)
          AND (:startTime IS NULL OR c.reviewTime >= :startTime)
          AND (:endTime IS NULL OR c.reviewTime <= :endTime)
    """)
    Page<ContractInfo> searchContractsPaged(
            @Param("partyA") String partyA,
            @Param("partyB") String partyB,
            @Param("minAmount") BigDecimal minAmount,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime,
            Pageable pageable
    );

    // ==================== 5. Token 统计 ====================

    /** 某段时间内的总 token 消耗 */
    @Query("SELECT SUM(c.totalTokens) FROM ContractInfo c WHERE c.reviewTime BETWEEN :start AND :end")
    Long sumTotalTokensByReviewTimeBetween(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("SELECT SUM(c.totalTokens) FROM ContractInfo c "
            + "WHERE c.tenantId = :tenantId AND c.reviewTime BETWEEN :start AND :end")
    Long sumTotalTokensByTenantIdAndReviewTimeBetween(@Param("tenantId") String tenantId,
                                                      @Param("start") LocalDateTime start,
                                                      @Param("end") LocalDateTime end);

    /** 某段时间内的输入 / 输出 token 分布 */
    @Query("SELECT SUM(c.promptTokens), SUM(c.completionTokens) FROM ContractInfo c WHERE c.reviewTime BETWEEN :start AND :end")
    List<Object[]> sumPromptAndCompletionTokens(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("SELECT SUM(c.promptTokens), SUM(c.completionTokens) FROM ContractInfo c "
            + "WHERE c.tenantId = :tenantId AND c.reviewTime BETWEEN :start AND :end")
    List<Object[]> sumPromptAndCompletionTokensByTenantId(@Param("tenantId") String tenantId,
                                                          @Param("start") LocalDateTime start,
                                                          @Param("end") LocalDateTime end);

    /** 按甲方汇总 token（找出 token 消耗最大的客户） */
    @Query("""
        SELECT c.partyA, SUM(c.totalTokens)
        FROM ContractInfo c
        WHERE c.reviewTime BETWEEN :start AND :end
        GROUP BY c.partyA
        ORDER BY SUM(c.totalTokens) DESC
    """)
    List<Object[]> sumTokensByPartyA(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("""
        SELECT c.partyA, SUM(c.totalTokens)
        FROM ContractInfo c
        WHERE c.tenantId = :tenantId AND c.reviewTime BETWEEN :start AND :end
        GROUP BY c.partyA
        ORDER BY SUM(c.totalTokens) DESC
    """)
    List<Object[]> sumTokensByPartyAByTenantId(@Param("tenantId") String tenantId,
                                               @Param("start") LocalDateTime start,
                                               @Param("end") LocalDateTime end);

    // ==================== 6. 台账组合查询（租户隔离） ====================

    @Query("""
        SELECT c FROM ContractInfo c
        WHERE c.tenantId = :tenantId
          AND (:partyA IS NULL OR c.partyA LIKE %:partyA%)
          AND (:partyB IS NULL OR c.partyB LIKE %:partyB%)
          AND (:jurisdiction IS NULL OR c.jurisdiction LIKE %:jurisdiction%)
          AND (:penaltyRate IS NULL OR c.penaltyRate LIKE %:penaltyRate%)
          AND (:minAmount IS NULL OR c.contractAmount >= :minAmount)
          AND (:startTime IS NULL OR c.reviewTime >= :startTime)
          AND (:endTime IS NULL OR c.reviewTime <= :endTime)
    """)
    Page<ContractInfo> searchLedger(@Param("tenantId") String tenantId,
                                    @Param("partyA") String partyA,
                                    @Param("partyB") String partyB,
                                    @Param("jurisdiction") String jurisdiction,
                                    @Param("penaltyRate") String penaltyRate,
                                    @Param("minAmount") BigDecimal minAmount,
                                    @Param("startTime") LocalDateTime startTime,
                                    @Param("endTime") LocalDateTime endTime,
                                    Pageable pageable);

}