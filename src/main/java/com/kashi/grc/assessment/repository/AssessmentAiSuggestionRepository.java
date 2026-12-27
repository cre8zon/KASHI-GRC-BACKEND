package com.kashi.grc.assessment.repository;

import com.kashi.grc.assessment.domain.AssessmentAiSuggestion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/** Simple derived queries only. */
@Repository
public interface AssessmentAiSuggestionRepository extends JpaRepository<AssessmentAiSuggestion, Long> {

    List<AssessmentAiSuggestion> findByTenantIdAndAssessmentId(Long tenantId, Long assessmentId);
}
