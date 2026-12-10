package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.ClientInfo;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ClientInfoRepository extends JpaRepository<ClientInfo, Long> {

    Optional<ClientInfo> findByName(String name);

    Optional<ClientInfo> findByIdAndTenantId(Long id, String tenantId);

    Optional<ClientInfo> findByNameAndTenantId(String name, String tenantId);

    List<ClientInfo> findAllByTenantId(String tenantId);

    long countByStatus(String status);

    List<ClientInfo> findAllByStatus(String status);

    @Query("""
            SELECT c FROM ClientInfo c
            WHERE c.tenantId = :tenantId
              AND (:status IS NULL OR c.status = :status)
              AND (:clientType IS NULL OR c.clientType = :clientType)
              AND (:keyword IS NULL
                   OR LOWER(c.name) LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(COALESCE(c.shortName, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(COALESCE(c.creditCode, '')) LIKE LOWER(CONCAT('%', :keyword, '%')))
            """)
    Page<ClientInfo> search(@Param("tenantId") String tenantId,
                            @Param("keyword") String keyword,
                            @Param("clientType") String clientType,
                            @Param("status") String status,
                            Pageable pageable);
}
