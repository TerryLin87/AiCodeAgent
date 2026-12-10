package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.CaseFile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CaseFileRepository extends JpaRepository<CaseFile, Long> {

    List<CaseFile> findByCaseIdOrderByIdDesc(Long caseId);

    long countByCaseId(Long caseId);
}
