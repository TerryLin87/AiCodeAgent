package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.CaseDeadline;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;

@Repository
public interface CaseDeadlineRepository extends JpaRepository<CaseDeadline, Long> {

    List<CaseDeadline> findByCaseIdOrderByDueDateAscIdAsc(Long caseId);

    List<CaseDeadline> findByStatusAndDueDateBeforeOrderByDueDateAsc(String status, LocalDate date);

    List<CaseDeadline> findByStatusAndDueDateBetweenOrderByDueDateAsc(String status,
                                                                      LocalDate start,
                                                                      LocalDate end);
}
