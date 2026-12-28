package com.kashi.grc.evidence.resolver;

import com.kashi.grc.evidence.domain.EvidenceRequest;
import com.kashi.grc.evidence.repository.EvidenceRequestRepository;
import com.kashi.grc.evidence.service.EvidenceRequestService;
import com.kashi.grc.evidence.service.EvidenceTagResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * A file uploaded to an evidence-library request becomes a version of it.
 *
 * The registration service creates the EvidenceRecord with
 * sourceEntityType = EVIDENCE_REQUEST and this tag, and the reuse engine then
 * links the version into the controls and tests of open engagements whose
 * matched tags include the request's UCF code.
 *
 * A request marked not applicable, or one without a code, still records the
 * file (so the version history is complete) but propagates nowhere.
 */
@Component
@RequiredArgsConstructor
public class EvidenceRequestTagResolver implements EvidenceTagResolver {

    private final EvidenceRequestRepository requestRepository;

    @Override
    public String entityType() {
        return EvidenceRequestService.ENTITY_TYPE;
    }

    @Override
    public String resolveTag(Long entityId, Long tenantId) {
        return requestRepository.findByIdAndIsDeletedFalse(entityId)
                .filter(r -> tenantId != null && tenantId.equals(r.getTenantId()))
                .filter(r -> r.getNotApplicableReason() == null)
                // Approval required: the version is held (untagged) until approved.
                .filter(r -> !Boolean.TRUE.equals(r.getApprovalRequired()))
                .map(EvidenceRequest::getControlCode)
                .orElse(null);
    }

    @Override
    public String resolveLabel(Long entityId, Long tenantId) {
        return requestRepository.findByIdAndIsDeletedFalse(entityId)
                .filter(r -> tenantId != null && tenantId.equals(r.getTenantId()))
                .map(EvidenceRequest::getTitle)
                .orElse(null);
    }
}
