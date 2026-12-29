package com.kashi.grc.evidence.service;

import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.evidence.domain.EvidenceLink;
import com.kashi.grc.evidence.domain.EvidenceRecord;
import com.kashi.grc.evidence.domain.EvidenceRequest;
import com.kashi.grc.evidence.domain.EvidenceRequestDraft;
import com.kashi.grc.evidence.event.AutomatedEvidenceRecordedEvent;
import com.kashi.grc.evidence.event.EvidenceRecordCreatedEvent;
import com.kashi.grc.evidence.repository.EvidenceLinkRepository;
import com.kashi.grc.evidence.repository.EvidenceRecordRepository;
import com.kashi.grc.evidence.repository.EvidenceRequestDraftRepository;
import com.kashi.grc.evidence.repository.EvidenceRequestRepository;
import com.kashi.grc.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Hybrid collection — an integration check feeds a library document.
 *
 * Each run of the check named on the document (integrationCheckKey) becomes a
 * DRAFT for the document's owner. Signing it off writes a normal version,
 * dated when the run collected it, which then reaches audits like any other
 * version. A run is evidence of the system's state; signing it off is the
 * owner confirming it is the document (the list of MFA-enrolled users really
 * is the full population, say).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvidenceHybridService {

    private final EvidenceRequestRepository      requestRepository;
    private final EvidenceRequestDraftRepository draftRepository;
    private final EvidenceRecordRepository       recordRepository;
    private final EvidenceLinkRepository         linkRepository;
    private final EvidenceRequestService         requestService;
    private final NotificationService            notificationService;
    private final ApplicationEventPublisher      eventPublisher;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onAutomatedRecord(AutomatedEvidenceRecordedEvent event) {
        try {
            EvidenceRecord run = recordRepository.findById(event.evidenceRecordId()).orElse(null);
            if (run == null || run.getIntegrationKey() == null || run.getTenantId() == null) return;
            for (EvidenceRequest r : requestRepository.findByTenantIdAndIntegrationCheckKeyAndIsDeletedFalse(
                    run.getTenantId(), run.getIntegrationKey())) {
                if (r.getNotApplicableReason() != null) continue;
                if (draftRepository.existsByRequestIdAndRunRecordId(r.getId(), run.getId())) continue;
                // Only the latest undecided run is worth signing off.
                for (EvidenceRequestDraft old : draftRepository.findByRequestIdAndStatus(r.getId(), EvidenceRequestDraft.Status.DRAFT)) {
                    old.setStatus(EvidenceRequestDraft.Status.SUPERSEDED);
                    old.setDecidedAt(LocalDateTime.now());
                    old.setDecisionNote("Superseded by a later run");
                    draftRepository.save(old);
                }
                draftRepository.save(EvidenceRequestDraft.builder()
                        .tenantId(run.getTenantId())
                        .requestId(r.getId())
                        .runRecordId(run.getId())
                        .checkKey(run.getIntegrationKey())
                        .collectedAt(run.getCollectedAt())
                        .result(run.getAutomationResult() == null ? null : run.getAutomationResult().name())
                        .summary(run.getAutomationMessage())
                        .build());
                if (r.getOwnerId() != null) {
                    notificationService.send(r.getOwnerId(), "EVIDENCE_REQUEST_DRAFT",
                            "A new run of " + run.getIntegrationKey() + " is ready to sign off as '" + r.getTitle() + "'.",
                            EvidenceRequestService.ENTITY_TYPE, r.getId());
                }
            }
        } catch (Exception e) {
            log.warn("[EVIDENCE-LIBRARY] Hybrid draft failed for record {}: {}", event.evidenceRecordId(), e.getMessage());
        }
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> drafts(Long requestId, Long tenantId) {
        requestService.getReadable(requestId, tenantId);
        List<EvidenceRequestDraft> list = draftRepository.findByRequestIdAndTenantIdOrderByCreatedAtDesc(requestId, tenantId);
        Set<Long> people = new HashSet<>();
        list.forEach(d -> people.add(d.getDecidedBy()));
        Map<Long, String> names = requestService.names(people);
        List<Map<String, Object>> out = new ArrayList<>();
        for (EvidenceRequestDraft d : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.getId());
            m.put("checkKey", d.getCheckKey());
            m.put("collectedAt", d.getCollectedAt());
            m.put("result", d.getResult());
            m.put("summary", d.getSummary());
            m.put("status", d.getStatus().name());
            m.put("decidedByName", names.get(d.getDecidedBy()));
            m.put("decidedAt", d.getDecidedAt());
            m.put("decisionNote", d.getDecisionNote());
            m.put("runRecordId", d.getRunRecordId());
            out.add(m);
        }
        return out;
    }

    /** Owner (or library manager) confirms the run as a version of the document. */
    @Transactional
    public Map<String, Object> signOff(Long requestId, Long draftId, String note, Long userId, Long tenantId) {
        EvidenceRequest r = requestService.getOwned(requestId, tenantId);
        EvidenceRequestDraft d = undecided(draftId, requestId, tenantId);
        EvidenceRecord run = recordRepository.findByIdAndTenantId(d.getRunRecordId(), tenantId)
                .orElseThrow(() -> new BusinessException("RUN_GONE", "The integration run behind this draft no longer exists."));
        String signer = requestService.names(Set.of(userId)).getOrDefault(userId, "the owner");
        LocalDateTime when = run.getCollectedAt() != null ? run.getCollectedAt() : LocalDateTime.now();

        boolean held = Boolean.TRUE.equals(r.getApprovalRequired());
        EvidenceRecord version = recordRepository.save(EvidenceRecord.builder()
                .tenantId(tenantId)
                .title(r.getTitle() + " — collected by " + d.getCheckKey() + " on " + when.toLocalDate()
                        + ", signed off by " + signer + " on " + LocalDateTime.now().toLocalDate())
                .description(note)
                .controlTag(held ? null : r.getControlCode())
                .collectionType(EvidenceRecord.CollectionType.MANUAL)
                .rawPayload(run.getRawPayload())
                .automationMessage(run.getAutomationMessage())
                .collectedAt(when)
                .validFrom(when)
                .sourceEntityType(EvidenceRequestService.ENTITY_TYPE)
                .sourceEntityId(r.getId())
                .uploadedBy(userId)
                .uploadedAt(LocalDateTime.now())
                .linkCount(1)
                .build());
        linkRepository.save(EvidenceLink.builder()
                .evidenceRecordId(version.getId())
                .targetEntityType(EvidenceRequestService.ENTITY_TYPE)
                .targetEntityId(r.getId())
                .tenantId(tenantId)
                .status(EvidenceLink.Status.ACCEPTED)
                .autoLinked(false)
                .matchedTagSnapshot(r.getControlCode())
                .linkedAt(LocalDateTime.now())
                .linkedBy(userId)
                .reviewedBy(userId)
                .reviewedAt(LocalDateTime.now())
                .build());

        d.setStatus(EvidenceRequestDraft.Status.SIGNED_OFF);
        d.setDecidedBy(userId);
        d.setDecidedAt(LocalDateTime.now());
        d.setDecisionNote(note);
        d.setVersionRecordId(version.getId());
        draftRepository.save(d);

        requestService.recompute(r);
        requestRepository.save(r);
        // Approval required: the signed-off version waits for an approver like any upload.
        if (r.getControlCode() != null && !held)
            eventPublisher.publishEvent(EvidenceRecordCreatedEvent.manual(version.getId(), tenantId, r.getControlCode()));
        return Map.of("versionRecordId", version.getId());
    }

    @Transactional
    public void discard(Long requestId, Long draftId, String note, Long userId, Long tenantId) {
        requestService.getOwned(requestId, tenantId);
        if (note == null || note.isBlank())
            throw new BusinessException("REASON_REQUIRED", "Say why this run is not being used.");
        EvidenceRequestDraft d = undecided(draftId, requestId, tenantId);
        d.setStatus(EvidenceRequestDraft.Status.DISCARDED);
        d.setDecidedBy(userId);
        d.setDecidedAt(LocalDateTime.now());
        d.setDecisionNote(note.trim());
        draftRepository.save(d);
    }

    private EvidenceRequestDraft undecided(Long draftId, Long requestId, Long tenantId) {
        EvidenceRequestDraft d = draftRepository.findByIdAndTenantId(draftId, tenantId)
                .filter(x -> x.getRequestId().equals(requestId))
                .orElseThrow(() -> new BusinessException("DRAFT_NOT_FOUND", "That draft was not found on this document."));
        if (d.getStatus() != EvidenceRequestDraft.Status.DRAFT)
            throw new BusinessException("DRAFT_DECIDED", "This draft was already " + d.getStatus().name().toLowerCase().replace('_', ' ') + ".");
        return d;
    }
}
