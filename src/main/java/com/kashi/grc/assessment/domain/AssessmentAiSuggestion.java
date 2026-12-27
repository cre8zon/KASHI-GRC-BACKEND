package com.kashi.grc.assessment.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * The AI's suggestion for one answer: a verdict (PASS / PARTIAL / FAIL) with a
 * one-line reason, and a note on the evidence. A reviewer may take it with one
 * click — which saves the verdict through the normal reviewer-eval endpoint,
 * with all its access checks — or ignore it.
 *
 * One row per question per assessment; a new run replaces it.
 * answerSubmittedAt records which answer was read, so a suggestion made before
 * the vendor changed the answer is shown as out of date.
 */
@Entity
@Table(name = "assessment_ai_suggestions", indexes = {
        @Index(name = "idx_ai_suggestion_assessment", columnList = "tenant_id, assessment_id"),
        @Index(name = "uk_ai_suggestion_question", columnList = "assessment_id, question_instance_id", unique = true)
})
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class AssessmentAiSuggestion extends TenantAwareEntity {

    @Column(name = "assessment_id", nullable = false)
    private Long assessmentId;

    @Column(name = "question_instance_id", nullable = false)
    private Long questionInstanceId;

    /** PASS | PARTIAL | FAIL */
    @Column(name = "verdict", nullable = false, length = 10)
    private String verdict;

    @Column(name = "reason", columnDefinition = "TEXT")
    private String reason;

    /** OK | MISSING | WEAK | UNRELATED | NOT_READ | NOT_NEEDED */
    @Column(name = "evidence_flag", length = 20)
    private String evidenceFlag;

    @Column(name = "evidence_note", columnDefinition = "TEXT")
    private String evidenceNote;

    /** When the answer that was read had been submitted. */
    @Column(name = "answer_submitted_at")
    private LocalDateTime answerSubmittedAt;

    @Column(name = "review_id")
    private Long reviewId;

    @Column(name = "interaction_id")
    private Long interactionId;
}
