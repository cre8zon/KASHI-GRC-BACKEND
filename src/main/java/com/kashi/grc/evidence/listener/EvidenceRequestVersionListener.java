package com.kashi.grc.evidence.listener;

import com.kashi.grc.evidence.event.EvidenceRecordCreatedEvent;
import com.kashi.grc.evidence.repository.EvidenceRecordRepository;
import com.kashi.grc.evidence.service.EvidenceRequestService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * A new version of a library request moves the request's status straight away
 * (Needs document → OK) instead of waiting for the nightly job. Uploads to a
 * request without a code publish no event; those are picked up when the
 * request is next opened and by the nightly job.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvidenceRequestVersionListener {

    private final EvidenceRecordRepository recordRepository;
    private final EvidenceRequestService   requestService;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onRecordCreated(EvidenceRecordCreatedEvent event) {
        try {
            recordRepository.findById(event.evidenceRecordId())
                    .filter(r -> EvidenceRequestService.ENTITY_TYPE.equals(r.getSourceEntityType()))
                    .ifPresent(r -> requestService.recomputeAndSave(r.getSourceEntityId()));
        } catch (Exception e) {
            log.warn("[EVIDENCE-LIBRARY] Could not refresh request for record {}: {}", event.evidenceRecordId(), e.getMessage());
        }
    }
}
