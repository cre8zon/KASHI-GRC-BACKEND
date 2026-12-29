package com.kashi.grc.evidence.domain;

import com.kashi.grc.common.domain.BaseEntity;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * A standing evidence request — a "document" in the evidence library.
 *
 * One request describes a piece of evidence the organisation produces again and
 * again (the quarterly access review, the annual pen test, the DR exercise).
 * Its versions are ordinary EvidenceRecord rows whose source entity is this
 * request (sourceEntityType = EVIDENCE_REQUEST, sourceEntityId = id), uploaded
 * through the shared evidence uploader — so there is no second file store, and
 * every version enters the reuse engine like any other upload.
 *
 * control_code is one UCF CONTROL-level code. Through the UCF crosswalk that
 * one code reaches every framework citation mapped to it, and the reuse engine
 * links each new version to the controls and tests of open engagements whose
 * matched tags include it. DOMAIN and FAMILY codes are refused on purpose: a
 * version tagged "IAM" would link to every identity control in every audit.
 *
 * Platform templates have tenant_id NULL and origin KASHI. An organisation
 * adopts one into its own copy, like platform policies and risks.
 */
@Entity
@Table(name = "evidence_requests",
        indexes = {
            @Index(name = "idx_evreq_tenant_status", columnList = "tenant_id,status,is_deleted"),
            @Index(name = "idx_evreq_code",          columnList = "tenant_id,control_code"),
        })
@Getter @Setter
@SuperBuilder
@NoArgsConstructor @AllArgsConstructor
public class EvidenceRequest extends BaseEntity {

    /** NULL for platform templates. */
    @Column(name = "tenant_id")
    private Long tenantId;

    @Column(name = "request_ref", length = 40)
    private String requestRef;

    @Column(nullable = false, length = 250)
    private String title;

    @Column(columnDefinition = "TEXT")
    private String description;

    /** What good evidence looks like — shown to whoever uploads it. */
    @Column(columnDefinition = "TEXT")
    private String guidance;

    @Column(name = "owner_id")
    private Long ownerId;

    /** One UCF CONTROL-level code, e.g. IAM-04.1. */
    @Column(name = "control_code", length = 40)
    private String controlCode;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private Cadence cadence = Cadence.ANNUAL;

    /** Days before the due date that the owner is reminded. */
    @Column(name = "reminder_days", nullable = false)
    @Builder.Default
    private Integer reminderDays = 14;

    @Enumerated(EnumType.STRING)
    @Column(name = "time_rule", nullable = false, length = 20)
    @Builder.Default
    private TimeRule timeRule = TimeRule.ANY_TIME;

    /** Derived by EvidenceRequestService.recompute — never set by a form. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private Status status = Status.NEEDS_DOCUMENT;

    @Column(name = "last_version_at") private LocalDateTime lastVersionAt;
    @Column(name = "next_due_at")     private LocalDateTime nextDueAt;
    @Column(name = "version_count", nullable = false)
    @Builder.Default
    private Integer versionCount = 0;

    /** Set when the request is marked not applicable; cleared on reactivate. */
    @Column(name = "not_applicable_reason", columnDefinition = "TEXT")
    private String notApplicableReason;

    /**
     * Hybrid collection: the integration check (IntegrationRun.checkKey) whose
     * runs become draft versions of this document for the owner to sign off.
     */
    @Column(name = "integration_check_key", length = 120) private String integrationCheckKey;

    /**
     * Versions need approval (by someone other than the uploader) before they
     * reach any audit or count towards the document's status. NULL = off.
     */
    @Column(name = "approval_required") private Boolean approvalRequired;

    /** Last day a reminder went out, so the daily job sends one a day at most. */
    @Column(name = "last_reminded_at") private LocalDateTime lastRemindedAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    @Builder.Default
    private Origin origin = Origin.TENANT;

    /** The platform template this copy was adopted from. */
    @Column(name = "source_template_id") private Long sourceTemplateId;

    @Column(name = "created_by", updatable = false) private Long createdBy;
    @Column(name = "updated_by")                   private Long updatedBy;

    @Column(name = "is_deleted", nullable = false)
    @Builder.Default
    private boolean isDeleted = false;

    public enum Cadence  { NONE, WEEKLY, MONTHLY, QUARTERLY, HALF_YEARLY, ANNUAL }
    public enum TimeRule { ANY_TIME, IN_AUDIT_PERIOD }
    public enum Status   { NEEDS_DOCUMENT, DUE_SOON, OK, EXPIRED, NOT_APPLICABLE }
    public enum Origin   { KASHI, TENANT }

    /** When a version dated {@code from} stops being current. NONE never does. */
    public static LocalDateTime dueAfter(LocalDateTime from, Cadence c) {
        if (from == null || c == null) return null;
        return switch (c) {
            case NONE        -> null;
            case WEEKLY      -> from.plusWeeks(1);
            case MONTHLY     -> from.plusMonths(1);
            case QUARTERLY   -> from.plusMonths(3);
            case HALF_YEARLY -> from.plusMonths(6);
            case ANNUAL      -> from.plusYears(1);
        };
    }
}
