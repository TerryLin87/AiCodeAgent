package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.ReviewTask;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.Optional;

public interface ReviewTaskRepository extends JpaRepository<ReviewTask, Long> {

    Optional<ReviewTask> findByIdAndTenantId(Long id, String tenantId);

    Optional<ReviewTask> findTopByTenantIdAndFilePathAndStatusInOrderByIdDesc(
            String tenantId, String filePath, Collection<String> statuses);
}
