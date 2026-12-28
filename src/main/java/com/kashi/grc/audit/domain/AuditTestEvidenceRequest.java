package com.kashi.grc.audit.domain;

import com.kashi.grc.common.domain.BaseEntity;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.SuperBuilder;

/**
 * A library test's "Evidence needed": the evidence-library documents a test
 * relies on. A manual test is Ready in an engagement when every document it
 * needs has a current version, and Needs document otherwise.
 *
 * A platform test (tenant_id NULL) points at platform templates; each
 * organisation's readiness resolves the template to its own adopted copy.
 */
@Entity
@Table(name = "audit_test_evidence_requests",
        uniqueConstraints = @UniqueConstraint(name = "uq_test_evreq", columnNames = {"test_id", "request_id"}),
        indexes = @Index(name = "idx_test_evreq_test", columnList = "test_id"))
@Getter @Setter
@SuperBuilder
@NoArgsConstructor @AllArgsConstructor
public class AuditTestEvidenceRequest extends BaseEntity {

    /** NULL for a mapping on a platform test. */
    @Column(name = "tenant_id") private Long tenantId;

    @Column(name = "test_id", nullable = false)    private Long testId;
    @Column(name = "request_id", nullable = false) private Long requestId;
    @Column(name = "created_by")                   private Long createdBy;
}
