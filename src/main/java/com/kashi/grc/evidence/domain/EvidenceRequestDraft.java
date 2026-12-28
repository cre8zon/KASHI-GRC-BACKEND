package com.kashi.grc.evidence.domain;

import com.kashi.grc.common.domain.BaseEntity;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * Hybrid collection: an integration run that a library document is fed by,
 * waiting for its owner to sign it off. Signing off turns it into a normal
 * version ("collected from Google Workspace on 31 Mar, signed off by Priya on
 * 2 Apr"); discarding records why it was not used. A newer run supersedes an
 * older draft that was never decided.
 */
@Entity
@Table(name = "evidence_request_drafts",
        indexes = @Index(name = "idx_evreq_draft_req", columnList = "request_id,status"))
@Getter @Setter
@SuperBuilder
@NoArgsConstructor @AllArgsConstructor
public class EvidenceRequestDraft extends BaseEntity {

    @Column(name = "tenant_id", nullable = false)  private Long tenantId;
    @Column(name = "request_id", nullable = false) private Long requestId;

    /** The AUTOMATED EvidenceRecord the integration run wrote. */
    @Column(name = "run_record_id", nullable = false) private Long runRecordId;
    @Column(name = "check_key", length = 120)          private String checkKey;
    @Column(name = "collected_at")                     private LocalDateTime collectedAt;
    @Column(name = "result", length = 20)              private String result;
    @Column(name = "summary", columnDefinition = "TEXT") private String summary;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private Status status = Status.DRAFT;

    @Column(name = "decided_by")  private Long decidedBy;
    @Column(name = "decided_at")  private LocalDateTime decidedAt;
    @Column(name = "decision_note", columnDefinition = "TEXT") private String decisionNote;

    /** The version record created on sign-off. */
    @Column(name = "version_record_id") private Long versionRecordId;

    public enum Status { DRAFT, SIGNED_OFF, DISCARDED, SUPERSEDED }
}
