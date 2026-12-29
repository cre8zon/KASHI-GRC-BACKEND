package com.kashi.grc.assessment.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * One AI review run over a vendor assessment's answers: its progress and the
 * assessment-level summary for the review lead. The per-answer suggestions
 * are AssessmentAiSuggestion rows.
 *
 * Advisory only. Nothing here ever becomes a verdict, a finding or a rating
 * without a reviewer choosing it.
 */
@Entity
@Table(name = "assessment_ai_reviews", indexes = {
        @Index(name = "idx_ai_review_assessment", columnList = "tenant_id, assessment_id")
})
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class AssessmentAiReview extends TenantAwareEntity {

    @Column(name = "assessment_id", nullable = false)
    private Long assessmentId;

    /** RUNNING | DONE | FAILED */
    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "questions_total")
    private Integer questionsTotal;

    @Column(name = "questions_reviewed")
    private Integer questionsReviewed;

    @Column(name = "summary", columnDefinition = "TEXT")
    private String summary;

    /** JSON arrays of strings / finding objects, as the model returned them (validated). */
    @Column(name = "strengths_json", columnDefinition = "TEXT")
    private String strengthsJson;

    @Column(name = "gaps_json", columnDefinition = "TEXT")
    private String gapsJson;

    @Column(name = "findings_json", columnDefinition = "TEXT")
    private String findingsJson;

    @Column(name = "error", length = 1000)
    private String error;

    @Column(name = "started_by")
    private Long startedBy;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;
}
