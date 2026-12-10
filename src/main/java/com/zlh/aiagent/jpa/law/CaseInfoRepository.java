package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.CaseInfo;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface CaseInfoRepository extends JpaRepository<CaseInfo, Long> {

    Optional<CaseInfo> findByIdAndTenantId(Long id, String tenantId);

    List<CaseInfo> findByTenantIdAndStatus(String tenantId, String status);

    long countByClientIdAndTenantId(Long clientId, String tenantId);

    long countByCaseNoStartingWithAndTenantId(String prefix, String tenantId);

    @Query("""
            SELECT c FROM CaseInfo c
            WHERE c.tenantId = :tenantId
              AND (:clientId IS NULL OR c.clientId = :clientId)
              AND (:caseType IS NULL OR c.caseType = :caseType)
              AND (:stage IS NULL OR c.stage = :stage)
              AND (:status IS NULL OR c.status = :status)
              AND (:keyword IS NULL
                   OR LOWER(c.caseName) LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(COALESCE(c.caseNo, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(COALESCE(c.clientName, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(COALESCE(c.cause, '')) LIKE LOWER(CONCAT('%', :keyword, '%')))
            """)
    Page<CaseInfo> search(@Param("tenantId") String tenantId,
                          @Param("keyword") String keyword,
                          @Param("caseType") String caseType,
                          @Param("stage") String stage,
                          @Param("status") String status,
                          @Param("clientId") Long clientId,
                          Pageable pageable);
}
