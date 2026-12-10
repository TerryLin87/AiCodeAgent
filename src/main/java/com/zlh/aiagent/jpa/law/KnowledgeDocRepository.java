package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.KnowledgeDoc;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface KnowledgeDocRepository extends JpaRepository<KnowledgeDoc, Long> {

    Optional<KnowledgeDoc> findByIdAndTenantId(Long id, String tenantId);

    @Query("""
            SELECT d FROM KnowledgeDoc d
            WHERE d.tenantId = :tenantId
              AND (:category IS NULL OR d.category = :category)
              AND (:keyword IS NULL
                   OR LOWER(d.title) LIKE LOWER(CONCAT('%', :keyword, '%'))
                   OR LOWER(COALESCE(d.originalFileName, '')) LIKE LOWER(CONCAT('%', :keyword, '%')))
            """)
    Page<KnowledgeDoc> search(@Param("tenantId") String tenantId,
                              @Param("keyword") String keyword,
                              @Param("category") String category,
                              Pageable pageable);
}
