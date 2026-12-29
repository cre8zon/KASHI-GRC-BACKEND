package com.kashi.grc.audit.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * A retest of a control after its deficiency was fixed.
 *
 * The control keeps its original conclusion — that is what was true when it
 * was tested, and the report must say so. A retest is recorded beside it, so
 * the report can read: "Exception noted 12 Mar. Remediated 14 Mar, retested
 * Effective 20 Mar."
 */
@Entity
@Table(name = "audit_control_retests",
        indexes = {
                @Index(name = "idx_acr_control", columnList = "control_instance_id"),
                @Index(name = "idx_acr_engagement", columnList = "engagement_id")
        })
@Getter @Setter
@lombok.experimental.SuperBuilder
@NoArgsConstructor @AllArgsConstructor
public class AuditControlRetest extends TenantAwareEntity {

    @Column(name = "engagement_id", nullable = false)
    private Long engagementId;

    @Column(name = "control_instance_id", nullable = false)
    private Long controlInstanceId;

    /** The finding whose fix is being retested (optional — a retest can follow a management response alone). */
    @Column(name = "finding_id")
    private Long findingId;

    /** EFFECTIVE or INEFFECTIVE — the outcome of the retest. */
    @Enumerated(EnumType.STRING)
    @Column(name = "result", nullable = false, length = 30)
    private AuditControlInstance.TestResult result;

    @Column(name = "retested_at", nullable = false)
    private LocalDateTime retestedAt;

    @Column(name = "retested_by", nullable = false)
    private Long retestedBy;

    @Column(name = "notes", columnDefinition = "TEXT")
    private String notes;
}
