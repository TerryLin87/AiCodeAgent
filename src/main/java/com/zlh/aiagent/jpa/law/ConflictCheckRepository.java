package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.ConflictCheck;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ConflictCheckRepository extends JpaRepository<ConflictCheck, Long> {

    Optional<ConflictCheck> findTopByCaseIdOrderByCheckedAtDesc(Long caseId);

    List<ConflictCheck> findByCaseIdOrderByCheckedAtDesc(Long caseId);
}
