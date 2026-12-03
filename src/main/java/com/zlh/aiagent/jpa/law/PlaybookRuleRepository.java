package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.PlaybookRule;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Repository
public interface PlaybookRuleRepository extends JpaRepository<PlaybookRule, Long> {

    // ==================== 1. 基础查询 ====================

    /**
     * 原有方法：根据合同类型查询（你的 PlaybookExtractorService 和 InternalApiController 依然在调它）
     */
    List<PlaybookRule> findByContractType(String contractType);

    /**
     * 按合同类型查询，并按稳定业务编号排序。
     *
     * <p>规则驱动的审查依赖“稳定的规则顺序”：同一版规则集下，
     * 无论重复审查多少次，命中项的产出顺序都必须一致，故按 ruleKey 排序，
     * 缺失 ruleKey 的旧数据退化为按 clauseType 排序。</p>
     */
    @Query("SELECT p FROM PlaybookRule p WHERE p.contractType = :contractType "
            + "ORDER BY COALESCE(p.ruleKey, p.clauseType) ASC, p.id ASC")
    List<PlaybookRule> findByContractTypeOrderByRuleKey(@Param("contractType") String contractType);

    /** 根据合同类型查询所有规则（按风险级别排序，高风险在前） */
    @Query("SELECT p FROM PlaybookRule p WHERE p.contractType = :contractType ORDER BY " +
            "CASE p.riskLevel WHEN 'HIGH' THEN 1 WHEN 'MEDIUM' THEN 2 WHEN 'LOW' THEN 3 ELSE 4 END")
    List<PlaybookRule> findByContractTypeOrderByRiskLevelDesc(@Param("contractType") String contractType);

    /** 根据合同类型和条款类型精确查找（比如查“采购合同”的“违约责任”） */
    List<PlaybookRule> findByContractTypeAndClauseType(String contractType, String clauseType);

    /** 模糊查询条款类型（比如搜“违约”能搜出“违约责任”、“违约金条款”） */
    List<PlaybookRule> findByClauseTypeContaining(String keyword);

    /** 查询某一风险级别的所有规则（比如列出所有的高风险规则） */
    List<PlaybookRule> findByRiskLevel(String riskLevel);

    // ==================== 2. 统计与检查 ====================

    /** 统计某类合同配置了多少条 Playbook 规则 */
    long countByContractType(String contractType);

    /**
     * 某类合同下已有的最大规则版本号。
     * 用于“从范本学习/批量重建规则”时递增版本，实现判据版本化。
     */
    @Query("SELECT MAX(p.version) FROM PlaybookRule p WHERE p.contractType = :contractType")
    Integer findMaxVersionByContractType(@Param("contractType") String contractType);

    /** 查询所有已配置的合同类型（去重） */
    @Query("SELECT DISTINCT p.contractType FROM PlaybookRule p")
    List<String> findAllContractTypes();

    /** 检查某个合同类型的某个条款是否已存在（防止重复配置） */
    boolean existsByContractTypeAndClauseType(String contractType, String clauseType);

    // ==================== 3. 批量维护 ====================

    /** 删除某类合同的所有旧规则（在“一键从范本学习”时先清空旧数据） */
    @Transactional
    @Modifying
    void deleteByContractType(String contractType);

    /** 批量更新某类合同下某一级别的风险（比如把采购合同的所有高风险降级为中风险） */
    @Transactional
    @Modifying
    @Query("UPDATE PlaybookRule p SET p.riskLevel = :newLevel WHERE p.contractType = :contractType AND p.riskLevel = :oldLevel")
    int updateRiskLevelByContractType(@Param("contractType") String contractType,
                                      @Param("oldLevel") String oldLevel,
                                      @Param("newLevel") String newLevel);
}