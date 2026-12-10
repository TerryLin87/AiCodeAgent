package com.zlh.aiagent.jpa;

import com.zlh.aiagent.data.entity.AgentRun;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AgentRunRepository extends JpaRepository<AgentRun, Long> {

    Page<AgentRun> findByTenantId(String tenantId, Pageable pageable);
}
