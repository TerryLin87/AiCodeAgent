package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.AuditLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface AuditLogRepository extends JpaRepository<AuditLog, Long> {

    Page<AuditLog> findByTenantIdOrderByIdDesc(String tenantId, Pageable pageable);
}
