package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.CaseTask;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

@Repository
public interface CaseTaskRepository extends JpaRepository<CaseTask, Long> {

    List<CaseTask> findByCaseIdOrderByIdAsc(Long caseId);

    List<CaseTask> findByStatusInAndDueDateBeforeOrderByDueDateAsc(Collection<String> statuses,
                                                                   LocalDate date);

    List<CaseTask> findByStatusInAndDueDateBetweenOrderByDueDateAsc(Collection<String> statuses,
                                                                    LocalDate start,
                                                                    LocalDate end);
}
