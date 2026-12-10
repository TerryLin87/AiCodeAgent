package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.CaseEvidence;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CaseEvidenceRepository extends JpaRepository<CaseEvidence, Long> {

    List<CaseEvidence> findByCaseIdOrderBySeqNoAscIdAsc(Long caseId);

    long countByCaseId(Long caseId);

    @Query("SELECT COALESCE(MAX(e.seqNo), 0) FROM CaseEvidence e WHERE e.caseId = :caseId")
    Integer maxSeqNo(@Param("caseId") Long caseId);
}
