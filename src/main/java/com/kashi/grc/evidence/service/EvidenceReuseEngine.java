package com.kashi.grc.evidence.service;

import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.repository.AuditControlInstanceRepository;
import com.kashi.grc.audit.repository.AuditEngagementRepository;
import com.kashi.grc.assessment.repository.AssessmentQuestionInstanceRepository;
import com.kashi.grc.evidence.domain.EvidenceLink;
import com.kashi.grc.evidence.domain.EvidenceRecord;
import com.kashi.grc.evidence.repository.EvidenceLinkRepository;
import com.kashi.grc.evidence.repository.EvidenceRecordRepository;
import com.kashi.grc.evidence.repository.EvidenceRequestRepository;
import com.kashi.grc.evidence.domain.EvidenceRequest;
import com.kashi.grc.audit.service.AuditPeriodService;
import com.kashi.grc.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * EvidenceReuseEngine — propagates evidence to all matching entities via tag.
 *
 * Two propagation paths:
 *
 *   propagate(recordId)          — MANUAL upload → EvidenceLink.ACCEPTED
 *       (UCF reuse: controls sharing a tag need the same evidence, so the
 *       copy needs no second review — the target counts it as submitted)
 *   propagateAutomated(recordId, isPass) — AUTOMATED collection:
 *       isPass=true  → EvidenceLink.AUTOMATION_VERIFIED (no human gate)
 *       isPass=false → EvidenceLink.PENDING_REVIEW (auditor must document exception)
 *
 * Modules register by implementing EvidenceTagMatcher SPI (@Component).
 * Engine discovers all implementations automatically — zero engine changes per module.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvidenceReuseEngine {

    private final EvidenceRecordRepository             evidenceRecordRepository;
    private final EvidenceLinkRepository               evidenceLinkRepository;
    private final AuditControlInstanceRepository       auditControlRepo;
    private final AuditEngagementRepository            auditEngagementRepo;
    private final AssessmentQuestionInstanceRepository assessmentQuestionRepo;
    private final List<EvidenceTagMatcher>             tagMatchers;
    private final NotificationService                  notificationService;
    private final EvidenceRequestRepository            evidenceRequestRepository;
    private final com.kashi.grc.ucf.repository.CommonControlMappingRepository commonControlMappingRepository;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;

    /**
     * Engagements that may still receive new evidence.
     *
     * FINAL_REPORT / CLOSED / CANCELLED are excluded: once the report is issued,
     * evidence appearing in scope without a documented decision is exactly what
     * a peer reviewer objects to. MANAGEMENT_RESPONSE is included deliberately —
     * that phase is when remediation evidence legitimately arrives.
     */
    private static final Set<AuditEngagement.Status> OPEN_FOR_EVIDENCE = EnumSet.of(
            AuditEngagement.Status.PLANNING,
            AuditEngagement.Status.FIELDWORK,
            AuditEngagement.Status.EVIDENCE_REVIEW,
            AuditEngagement.Status.DRAFT_REPORT,
            AuditEngagement.Status.MANAGEMENT_RESPONSE
    );

    // ── KashiLink propagation entry point ─────────────────────────────────────

    /**
     * Propagate a COMMITTED evidence record to every matching entity instance.
     *
     * Deliberately synchronous — the caller owns threading:
     *   MANUAL    → EvidencePropagationListener (@Async + AFTER_COMMIT)
     *   AUTOMATED → IntegrationRunner (inline; record already visible in-tx)
     *
     * This method used to be @Async, which raced the caller's uncommitted
     * transaction: the pool thread ran findById() before EvidenceService.create()
     * had committed, found nothing, and logged "No tag on record N — skipping"
     * for a record that definitely had a tag.
     *
     * @return number of NEW links created (0 is the signature of tag drift)
     */
    @Transactional
    public int propagate(Long evidenceRecordId, boolean automatedPass) {
        return propagateInternal(evidenceRecordId, automatedPass);
    }

    // ── AUTOMATED propagation (called synchronously by IntegrationRunner) ─────

    @Transactional
    public int propagateAutomated(Long evidenceRecordId, boolean isPass) {
        return propagateInternal(evidenceRecordId, isPass);
    }

    private int propagateInternal(Long evidenceRecordId, boolean automatedPass) {
        EvidenceRecord record = evidenceRecordRepository.findById(evidenceRecordId).orElse(null);
        // Hybrid collection: library documents fed by this check get a draft
        // version — tag or no tag, so it is raised before the tag check below.
        if (record != null && record.getCollectionType() == EvidenceRecord.CollectionType.AUTOMATED
                && record.getIntegrationKey() != null) {
            eventPublisher.publishEvent(new com.kashi.grc.evidence.event.AutomatedEvidenceRecordedEvent(
                    record.getId(), record.getTenantId()));
        }
        if (record == null || record.getControlTag() == null) {
            log.debug("[EVIDENCE-REUSE] No tag on record {} — skipping", evidenceRecordId);
            return 0;
        }

        String tag      = record.getControlTag();
        Long   tenantId = record.getTenantId();
        // AUTOMATION_VERIFIED for automated PASS, PENDING_REVIEW for a failed
        // automated check (needs a documented exception), ACCEPTED for reuse.
        EvidenceLink.Status linkStatus = reuseStatus(record, automatedPass
                ? EvidenceLink.Status.AUTOMATION_VERIFIED
                : EvidenceLink.Status.PENDING_REVIEW);

        int newLinks = 0;

        // KashiLink: which engagements may receive this record. Filters out closed
        // engagements AND engagements whose audit period does not overlap the
        // evidence validity window — without this, a 2024 pen-test report with a
        // null validUntil links into a 2027 audit as current evidence.
        Set<Long> eligibleEngagements = eligibleEngagements(tenantId, record);
        boolean library = isLibraryVersion(record);
        if (library) eligibleEngagements = withinTimeRule(record, eligibleEngagements);

        log.info("[EVIDENCE-REUSE] Propagating | recordId={} | tag={} | status={} | tenantId={} | eligibleEngagements={}",
                evidenceRecordId, tag, linkStatus, tenantId, eligibleEngagements.size());

        // ── Audit control instances ───────────────────────────────────────────
        for (Map<String, Object> match : auditControlRepo.findByTenantIdAndControlTagSnapshot(tenantId, tag)) {
            Long instanceId   = (Long) match.get("id");
            Long auditorId    = (Long) match.get("assignedAuditorId");
            Long engagementId = (Long) match.get("engagementId");
            if (engagementId != null && !eligibleEngagements.contains(engagementId)) continue;
            if (createLink(record, "AUDIT_CONTROL_INSTANCE", instanceId, tenantId, linkStatus)) {
                newLinks++;
                if (auditorId != null && linkStatus == EvidenceLink.Status.PENDING_REVIEW) {
                    notificationService.send(auditorId, "EVIDENCE_AUTO_LINKED",
                            "Evidence '" + record.getTitle() + "' was auto-linked. Please review.",
                            "EVIDENCE_RECORD", evidenceRecordId);
                } else if (auditorId != null && linkStatus == EvidenceLink.Status.ACCEPTED) {
                    notificationService.send(auditorId, "EVIDENCE_AUTO_LINKED",
                            "Evidence '" + record.getTitle() + "' was reused on a control linked to the same requirement.",
                            "AUDIT_CONTROL_INSTANCE", instanceId);
                }
            }
        }

        // ── Assessment question instances ─────────────────────────────────────
        // Library versions are the organisation's own documents; they never
        // answer a vendor's questionnaire for it.
        for (Map<String, Object> match : library ? List.<Map<String, Object>>of()
                : assessmentQuestionRepo.findByTenantIdAndQuestionTagSnapshot(tenantId, tag)) {
            Long instanceId  = (Long) match.get("id");
            Long responderId = (Long) match.get("assignedUserId");
            if (createLink(record, "ASSESSMENT_QUESTION_INSTANCE", instanceId, tenantId, linkStatus)) {
                newLinks++;
                if (responderId != null && linkStatus != EvidenceLink.Status.AUTOMATION_VERIFIED) {
                    notificationService.send(responderId, "EVIDENCE_AUTO_LINKED",
                            "Evidence '" + record.getTitle() + "' was auto-linked to your assessment question.",
                            "EVIDENCE_RECORD", evidenceRecordId);
                }
            }
        }

        // ── SPI matchers (AuditTestEvidenceMatcher, AuditPolicyEvidenceMatcher...) ──
        for (EvidenceTagMatcher matcher : tagMatchers) {
            try {
                for (EvidenceTagMatcher.MatchResult r : matcher.findMatches(tag, tenantId)) {
                    // null engagementId = not engagement-scoped, always allowed
                    if (r.engagementId() != null && !eligibleEngagements.contains(r.engagementId())) continue;
                    if (createLink(record, r.entityType(), r.entityId(), tenantId, linkStatus)) {
                        newLinks++;
                        if (r.responsibleUserId() != null && linkStatus == EvidenceLink.Status.PENDING_REVIEW) {
                            notificationService.send(r.responsibleUserId(), "EVIDENCE_AUTO_LINKED",
                                    "Evidence '" + record.getTitle() + "' was auto-linked. Please review.",
                                    "EVIDENCE_RECORD", evidenceRecordId);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[EVIDENCE-REUSE] Matcher {} failed: {}", matcher.getClass().getSimpleName(), e.getMessage());
            }
        }

        if (newLinks > 0) {
            record.setLinkCount(record.getLinkCount() + newLinks);
            evidenceRecordRepository.save(record);
        }

        log.info("[EVIDENCE-REUSE] Done | recordId={} | newLinks={}", evidenceRecordId, newLinks);
        return newLinks;
    }

    // ── Accept / Reject ───────────────────────────────────────────────────────

    @Transactional
    public void acceptLink(Long linkId, Long reviewedBy, String note, Long tenantId) {
        EvidenceLink link = evidenceLinkRepository.findByIdAndTenantId(linkId, tenantId)
                .orElseThrow(() -> new com.kashi.grc.common.exception.ResourceNotFoundException("EvidenceLink", linkId));
        link.setStatus(EvidenceLink.Status.ACCEPTED);
        link.setReviewedBy(reviewedBy);
        link.setReviewedAt(LocalDateTime.now());
        link.setReviewerNote(note);
        evidenceLinkRepository.save(link);
        // Accepted evidence IS evidence: let the target's module record it as such.
        eventPublisher.publishEvent(new com.kashi.grc.evidence.event.EvidenceLinkAcceptedEvent(
                link.getTargetEntityType(), link.getTargetEntityId(), reviewedBy, tenantId));
    }

    /**
     * One-off catch-up for reused links created before reuse stopped needing a
     * review: accepts them and publishes the accepted event, so their controls
     * count as submitted through the normal path (checklist, delegations,
     * section auto-submit). Idempotent — an accepted link is not found again.
     */
    @Transactional
    public int acceptPendingReuse() {
        List<EvidenceLink> pending = evidenceLinkRepository.findPendingReuse(
                EvidenceLink.Status.PENDING_REVIEW, EvidenceRecord.CollectionType.AUTOMATED);
        for (EvidenceLink link : pending) {
            link.setStatus(EvidenceLink.Status.ACCEPTED);
            link.setReviewedAt(LocalDateTime.now());
            link.setReviewerNote("Reused evidence — accepted without review");
            evidenceLinkRepository.save(link);
            eventPublisher.publishEvent(new com.kashi.grc.evidence.event.EvidenceLinkAcceptedEvent(
                    link.getTargetEntityType(), link.getTargetEntityId(), null, link.getTenantId()));
        }
        if (!pending.isEmpty()) log.info("[EVIDENCE-REUSE] Accepted {} reused link(s) left pending review", pending.size());
        return pending.size();
    }

    /**
     * A new run of an integration check supersedes that check's earlier
     * UNREVIEWED failures on the same target: if it now passes, the old fail is
     * no longer true; if it fails again, only the latest failure needs review.
     * Superseded links become EXPIRED with a note (the status column is an enum
     * the schema already knows). Earlier passes are kept — they evidence the
     * control operating over the period.
     */
    private void supersedeOlderRuns(EvidenceRecord record, String targetType, Long targetId) {
        if (record.getIntegrationKey() == null) return;
        for (EvidenceLink old : evidenceLinkRepository.findOlderPendingRuns(
                targetType, targetId, record.getIntegrationKey(), record.getId(), EvidenceLink.Status.PENDING_REVIEW)) {
            supersede(old, record.getCollectedAt());
        }
    }

    private void supersede(EvidenceLink old, LocalDateTime byRunAt) {
        old.setStatus(EvidenceLink.Status.EXPIRED);
        old.setReviewedAt(LocalDateTime.now());
        old.setReviewerNote(SUPERSEDED_NOTE + (byRunAt != null ? " on " + byRunAt.toLocalDate() : ""));
        evidenceLinkRepository.save(old);
        evidenceRecordRepository.findById(old.getEvidenceRecordId()).ifPresent(r -> {
            r.setLinkCount(Math.max(0, r.getLinkCount() - 1));
            evidenceRecordRepository.save(r);
        });
    }

    /** Prefix the UI reads to label an EXPIRED link "Superseded". */
    public static final String SUPERSEDED_NOTE = "Superseded by a later run";

    /** Catch-up of supersedeOlderRuns for failures recorded before it existed. Idempotent. */
    @Transactional
    public int supersedeStaleFailures() {
        List<EvidenceLink> stale = evidenceLinkRepository.findSupersededPendingRuns(EvidenceLink.Status.PENDING_REVIEW);
        stale.forEach(l -> supersede(l, null));
        if (!stale.isEmpty()) log.info("[EVIDENCE-REUSE] Superseded {} integration failure(s) a later run replaced", stale.size());
        return stale.size();
    }

    @Transactional
    public void rejectLink(Long linkId, Long reviewedBy, String note, Long tenantId) {
        EvidenceLink link = evidenceLinkRepository.findByIdAndTenantId(linkId, tenantId)
                .orElseThrow(() -> new com.kashi.grc.common.exception.ResourceNotFoundException("EvidenceLink", linkId));
        EvidenceLink.Status previousStatus = link.getStatus();
        link.setStatus(EvidenceLink.Status.REJECTED);
        link.setReviewedBy(reviewedBy);
        link.setReviewedAt(LocalDateTime.now());
        link.setReviewerNote(note);
        evidenceLinkRepository.save(link);

        // KashiLink: linkCount was only ever incremented, so the counter shown on
        // the evidence record drifted upward and never came back down.
        if (previousStatus != EvidenceLink.Status.REJECTED) {
            evidenceRecordRepository.findById(link.getEvidenceRecordId()).ifPresent(r -> {
                r.setLinkCount(Math.max(0, r.getLinkCount() - 1));
                evidenceRecordRepository.save(r);
            });
        }
    }

    @Transactional
    public void expireStaleLinks() {
        evidenceRecordRepository.findByExpiredFalseAndValidUntilBefore(LocalDateTime.now())
                .forEach(record -> {
                    record.setExpired(true);
                    evidenceRecordRepository.save(record);
                    int count = evidenceLinkRepository.expireByEvidenceRecordId(record.getId());
                    record.setLinkCount(0);   // KashiLink: every live link is now EXPIRED
                    evidenceRecordRepository.save(record);
                    log.info("[EVIDENCE-REUSE] Expired {} links for recordId={}", count, record.getId());
                });
    }

    public List<EvidenceLink> getLinksForEntity(String entityType, Long entityId, Long tenantId) {
        return evidenceLinkRepository.findByTargetEntityTypeAndTargetEntityIdAndTenantId(entityType, entityId, tenantId);
    }

    public List<EvidenceLink> getLinksForRecord(Long evidenceRecordId, Long tenantId) {
        return evidenceLinkRepository.findByEvidenceRecordIdAndTenantId(evidenceRecordId, tenantId);
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * KashiLink PULL side — link an EXISTING evidence record to a target entity.
     *
     * Propagation is push-only: it fires once, when evidence is created, and never
     * runs again. That leaves a new engagement starting empty even when the tenant
     * already holds evidence under the same tags. This is the entry point the
     * backfill uses to close that gap.
     *
     * @return true if a new link was created, false if one already existed
     */
    @Transactional
    public boolean linkRecordTo(Long evidenceRecordId, String targetEntityType, Long targetEntityId,
                                Long tenantId, EvidenceLink.Status status) {
        EvidenceRecord record = evidenceRecordRepository.findById(evidenceRecordId).orElse(null);
        if (record == null || !tenantId.equals(record.getTenantId())) return false;

        if (createLink(record, targetEntityType, targetEntityId, tenantId, status)) {
            record.setLinkCount(record.getLinkCount() + 1);
            evidenceRecordRepository.save(record);
            return true;
        }
        return false;
    }

    /** Engagement IDs this record is allowed to reach. */
    private Set<Long> eligibleEngagements(Long tenantId, EvidenceRecord record) {
        Set<Long> ids = new HashSet<>();
        for (AuditEngagement e : auditEngagementRepo.findByTenantId(tenantId)) {
            if (e.getStatus() != null && !OPEN_FOR_EVIDENCE.contains(e.getStatus())) continue;
            if (!periodsOverlap(record, e)) continue;
            ids.add(e.getId());
        }
        return ids;
    }

    /**
     * Evidence is in scope for an engagement when its validity window overlaps the
     * audit period. Nulls are open-ended on both sides: evidence with no expiry is
     * treated as still valid, and an engagement with no planned dates accepts
     * anything. That keeps existing data working while gating the cases that matter.
     */
    public static boolean periodsOverlap(EvidenceRecord r, AuditEngagement e) {
        LocalDateTime periodStart = e.getPlannedStart();
        LocalDateTime periodEnd   = e.getPlannedEnd();

        // Evidence expired before the audit period began
        if (r.getValidUntil() != null && periodStart != null
                && r.getValidUntil().isBefore(periodStart)) {
            return false;
        }
        // Evidence only becomes valid after the audit period ended
        if (r.getValidFrom() != null && periodEnd != null
                && r.getValidFrom().isAfter(periodEnd)) {
            return false;
        }
        return true;
    }

    /**
     * Reuse needs no review. Controls share a tag because the UCF maps them to
     * the same requirement, so evidence accepted for one is evidence for the
     * other; asking a reviewer to approve every copy added a step nobody could
     * take. Only a FAILED automated check stays PENDING_REVIEW — that needs an
     * exception documented. Applies to propagation and to the backfill alike.
     */
    private static EvidenceLink.Status reuseStatus(EvidenceRecord record, EvidenceLink.Status requested) {
        // Evidence-library versions are reviewed once per engagement: they
        // arrive "From library" awaiting review, and the auditor accepts them
        // one by one or all at once (POST /v1/evidence-requests/engagements/{id}/accept).
        if (isLibraryVersion(record) && record.getCollectionType() != EvidenceRecord.CollectionType.AUTOMATED) {
            return EvidenceLink.Status.PENDING_REVIEW;
        }
        if (requested == EvidenceLink.Status.PENDING_REVIEW
                && record.getCollectionType() != EvidenceRecord.CollectionType.AUTOMATED) {
            return EvidenceLink.Status.ACCEPTED;
        }
        return requested;
    }

    /**
     * True when the target control's own framework clause is mapped to this
     * common control as SUBSET_OF or INTERSECTS_WITH — the evidence answers
     * part of the clause, not all of it. Only control instances carry a clause.
     */
    private boolean isPartialFor(String tag, String targetType, Long targetId) {
        if (tag == null || !"AUDIT_CONTROL_INSTANCE".equals(targetType)) return false;
        try {
            com.kashi.grc.audit.domain.AuditControlInstance c = auditControlRepo.findById(targetId).orElse(null);
            if (c == null || c.getControlCodeSnapshot() == null || c.getFrameworkRefSnapshot() == null) return false;
            return commonControlMappingRepository.findByCommonControlCodeAndActiveTrue(tag).stream()
                    .filter(m -> c.getFrameworkRefSnapshot().equalsIgnoreCase(m.getFrameworkRef()))
                    .filter(m -> c.getControlCodeSnapshot().trim().equalsIgnoreCase(m.getCitation() == null ? "" : m.getCitation().trim()))
                    .anyMatch(m -> m.getRelationship() != null
                            && (m.getRelationship().name().equals("SUBSET_OF") || m.getRelationship().name().equals("INTERSECTS_WITH")));
        } catch (Exception e) {
            log.debug("[EVIDENCE-REUSE] Partial check skipped for {}:{} — {}", targetType, targetId, e.getMessage());
            return false;
        }
    }

    /** A version of an evidence-library request (EvidenceRequest). */
    static boolean isLibraryVersion(EvidenceRecord record) {
        return "EVIDENCE_REQUEST".equals(record.getSourceEntityType());
    }

    /**
     * IN_AUDIT_PERIOD requests: a version reaches only engagements whose audit
     * period contains its effective date. Engagements without a period, and
     * ANY_TIME requests, are not narrowed.
     */
    private Set<Long> withinTimeRule(EvidenceRecord record, Set<Long> engagementIds) {
        EvidenceRequest req = record.getSourceEntityId() == null ? null
                : evidenceRequestRepository.findById(record.getSourceEntityId()).orElse(null);
        if (req == null || req.getTimeRule() != EvidenceRequest.TimeRule.IN_AUDIT_PERIOD) return engagementIds;
        LocalDateTime when = record.getValidFrom() != null ? record.getValidFrom() : record.getUploadedAt();
        Set<Long> kept = new HashSet<>();
        for (Long id : engagementIds) {
            AuditEngagement e = auditEngagementRepo.findById(id).orElse(null);
            if (e == null) continue;
            AuditPeriodService.Position p = AuditPeriodService.position(e, when == null ? null : when.toLocalDate());
            if (p == AuditPeriodService.Position.IN_PERIOD || p == AuditPeriodService.Position.NO_PERIOD) kept.add(id);
        }
        return kept;
    }

    private boolean createLink(EvidenceRecord record, String targetType, Long targetId,
                               Long tenantId, EvidenceLink.Status status) {
        status = reuseStatus(record, status);
        if (evidenceLinkRepository.existsByEvidenceRecordIdAndTargetEntityTypeAndTargetEntityId(
                record.getId(), targetType, targetId)) {
            return false;
        }
        // Partial: the target's clause is only partly covered by the evidence's
        // common control. Needs review, even where reuse is otherwise accepted.
        boolean partial = record.getCollectionType() != EvidenceRecord.CollectionType.AUTOMATED
                && isPartialFor(record.getControlTag(), targetType, targetId);
        if (partial) status = EvidenceLink.Status.PENDING_REVIEW;
        try {
            evidenceLinkRepository.save(EvidenceLink.builder()
                    .partialMatch(partial ? Boolean.TRUE : null)
                    .evidenceRecordId(record.getId())
                    .targetEntityType(targetType)
                    .targetEntityId(targetId)
                    .tenantId(tenantId)
                    .status(status)
                    .autoLinked(true)
                    .matchedTagSnapshot(record.getControlTag())
                    .linkedAt(LocalDateTime.now())
                    .build());
            supersedeOlderRuns(record, targetType, targetId);
            if (status == EvidenceLink.Status.AUTOMATION_VERIFIED || status == EvidenceLink.Status.ACCEPTED) {
                eventPublisher.publishEvent(new com.kashi.grc.evidence.event.EvidenceLinkAcceptedEvent(
                        targetType, targetId, null, tenantId));
            }
            return true;
        } catch (Exception e) {
            log.debug("[EVIDENCE-REUSE] Duplicate link skipped for {}:{}", targetType, targetId);
            return false;
        }
    }
}