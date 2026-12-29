package com.kashi.grc.evidence.service;

import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.evidence.domain.EvidenceRequest;
import com.kashi.grc.evidence.spi.EvidenceTargetAccessPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Who may see and upload versions of an evidence-library request.
 *
 *   read    evidence_request:read or evidence_request:manage
 *   upload  the request's owner, or evidence_request:manage
 *   review  evidence_request:manage (links on the request itself are its own
 *           origin links; auditors review library evidence on their controls,
 *           where the audit policy decides)
 *
 * Platform templates take no uploads: a template is adopted first.
 */
@Component
@RequiredArgsConstructor
public class EvidenceRequestAccessPolicy implements EvidenceTargetAccessPolicy {

    public static final String READ   = "evidence_request:read";
    public static final String MANAGE = "evidence_request:manage";

    private final EvidenceRequestService requestService;
    private final PermissionGate               permissionGate;
    private final UtilityService               utilityService;

    @Override
    public boolean supports(String entityType) {
        return EvidenceRequestService.ENTITY_TYPE.equals(entityType);
    }

    @Override
    public void requireReadable(String entityType, Long entityId) {
        permissionGate.require(READ, MANAGE);
        requestService.getReadable(entityId, utilityService.getLoggedInDataContext().getTenantId());
    }

    @Override
    public void requireCanAttach(String entityType, Long entityId, Long userId) {
        EvidenceRequest r = requestService.getOwned(entityId, utilityService.getLoggedInDataContext().getTenantId());
        if (r.getNotApplicableReason() != null)
            throw new BusinessException("REQUEST_NOT_APPLICABLE",
                    "This document is marked not applicable. Reactivate it before uploading a version.");
        if (userId != null && userId.equals(r.getOwnerId())) return;
        if (permissionGate.isPlatform() || permissionGate.hasAny(MANAGE)) return;
        throw new BusinessException("PERMISSION_DENIED",
                "Only the document's owner, or someone who manages the evidence library, can upload a version.",
                HttpStatus.FORBIDDEN);
    }

    @Override
    public void requireCanReview(String entityType, Long entityId, Long userId) {
        permissionGate.require(MANAGE);
    }
}
