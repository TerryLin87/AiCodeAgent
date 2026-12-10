package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.CaseParty;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

@Repository
public interface CasePartyRepository extends JpaRepository<CaseParty, Long> {

    List<CaseParty> findByCaseIdOrderByIdAsc(Long caseId);

    List<CaseParty> findByCaseIdIn(Collection<Long> caseIds);

    @Transactional
    void deleteByCaseId(Long caseId);
}
