package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.ContractElement;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Repository
public interface ContractElementRepository extends JpaRepository<ContractElement, Long> {

    List<ContractElement> findByContractIdOrderByIdAsc(Long contractId);

    @Transactional
    void deleteByContractId(Long contractId);
}
