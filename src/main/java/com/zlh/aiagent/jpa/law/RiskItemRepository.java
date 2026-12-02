package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.RiskItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Repository
public interface RiskItemRepository extends JpaRepository<RiskItem, Long> {

    /** 按审查记录查风险项，高风险在前 */
    List<RiskItem> findByContractIdOrderByRiskLevelAscIdAsc(Long contractId);

    /** 按合同文件名查（同一文件多次审查全部返回，最新在前） */
    List<RiskItem> findByFilePathOrderByCreateTimeDesc(String filePath);

    /** 统计某次审查的风险条数 */
    long countByContractId(Long contractId);

    /** 按审查记录删除（重新审查时清理旧数据） */
    void deleteByContractId(Long contractId);
}
