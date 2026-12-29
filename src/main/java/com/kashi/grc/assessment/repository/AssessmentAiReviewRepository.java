package com.kashi.grc.assessment.repository;

import com.kashi.grc.assessment.domain.AssessmentAiReview;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/** Simple derived queries only. */
@Repository
public interface AssessmentAiReviewRepository extends JpaRepository<AssessmentAiReview, Long> {

    Optional<AssessmentAiReview> findFirstByTenantIdAndAssessmentIdOrderByIdDesc(Long tenantId, Long assessmentId);
}
