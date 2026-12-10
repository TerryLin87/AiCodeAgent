package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.DraftDoc;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface DraftDocRepository extends JpaRepository<DraftDoc, Long> {

    Optional<DraftDoc> findByIdAndTenantId(Long id, String tenantId);

    @Query("""
            SELECT d FROM DraftDoc d WHERE d.tenantId = :tenantId
            AND (:keyword IS NULL
                 OR LOWER(d.title) LIKE LOWER(CONCAT('%', :keyword, '%'))
                 OR LOWER(COALESCE(d.caseName, '')) LIKE LOWER(CONCAT('%', :keyword, '%')))
            """)
    Page<DraftDoc> search(@Param("tenantId") String tenantId,
                          @Param("keyword") String keyword,
                          Pageable pageable);
}
