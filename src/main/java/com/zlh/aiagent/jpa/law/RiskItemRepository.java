package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.RiskItem;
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

    /** 统计某次审查的风险条数 */
    long countByContractId(Long contractId);

    /** 按审查记录删除（重新审查时清理旧数据） */
    void deleteByContractId(Long contractId);
}
