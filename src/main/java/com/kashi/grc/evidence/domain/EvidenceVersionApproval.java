package com.kashi.grc.evidence.domain;

import com.kashi.grc.common.domain.BaseEntity;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * Approval of one version of a library document that requires it. Until a
 * version is approved it is kept on the document but reaches no audit; the
 * approver is never the person who uploaded it.
 */
@Entity
@Table(name = "evidence_version_approvals",
        uniqueConstraints = @UniqueConstraint(name = "uq_evver_approval", columnNames = "evidence_record_id"))
@Getter @Setter
@SuperBuilder
@NoArgsConstructor @AllArgsConstructor
public class EvidenceVersionApproval extends BaseEntity {

    @Column(name = "tenant_id", nullable = false)          private Long tenantId;
    @Column(name = "request_id", nullable = false)         private Long requestId;
    @Column(name = "evidence_record_id", nullable = false) private Long evidenceRecordId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private Decision decision;

    @Column(name = "decided_by", nullable = false) private Long decidedBy;
    @Column(name = "decided_at", nullable = false) private LocalDateTime decidedAt;
    @Column(columnDefinition = "TEXT")             private String note;

    public enum Decision { APPROVED, REJECTED }
}
