package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.ContractReviewProfile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ContractReviewProfileRepository extends JpaRepository<ContractReviewProfile, Long> {

    List<ContractReviewProfile> findByActiveTrueOrderByIdAsc();

    List<ContractReviewProfile> findAllByOrderByIdAsc();
}
