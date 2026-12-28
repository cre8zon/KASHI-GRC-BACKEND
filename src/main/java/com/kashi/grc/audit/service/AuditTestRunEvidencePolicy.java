package com.kashi.grc.audit.service;

import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.domain.AuditTestInstance;
import com.kashi.grc.audit.domain.AuditTestRun;
import com.kashi.grc.audit.repository.AuditEngagementRepository;
import com.kashi.grc.audit.repository.AuditTestInstanceRepository;
import com.kashi.grc.audit.repository.AuditTestRunRepository;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.evidence.spi.EvidenceTargetAccessPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Evidence on one sample or run of a test (entityType AUDIT_TEST_RUN):
 * readable by whoever can read the engagement; attached and reviewed by
 * whoever may record the test's result, while fieldwork is open.
 */
@Component
@RequiredArgsConstructor
public class AuditTestRunEvidencePolicy implements EvidenceTargetAccessPolicy {

    public static final String RUN = "AUDIT_TEST_RUN";

    private final AuditTestRunRepository      runRepo;
    private final AuditTestInstanceRepository testRepo;
    private final AuditEngagementRepository   engagementRepo;
    private final ControlAccessGuard          guard;

    @Override
    public boolean supports(String entityType) {
        return RUN.equals(entityType);
    }

    @Override
    public void requireReadable(String entityType, Long entityId) {
        AuditTestInstance t = test(entityId);
        guard.requireReadable(t.getTenantId(), t.getEngagementId());
    }

    @Override
    public void requireCanAttach(String entityType, Long entityId, Long userId) {
        AuditTestInstance t = test(entityId);
        guard.requireReadable(t.getTenantId(), t.getEngagementId());
        guard.requireCanRecordTestResult(t, userId);
        AuditEngagement e = engagementRepo.findById(t.getEngagementId()).orElse(null);
        if (e != null && (e.getStatus() == AuditEngagement.Status.FINAL_REPORT
                || e.getStatus() == AuditEngagement.Status.CLOSED || e.getStatus() == AuditEngagement.Status.CANCELLED))
            throw new BusinessException("ENGAGEMENT_LOCKED", "Fieldwork is closed for this engagement.");
    }

    @Override
    public void requireCanReview(String entityType, Long entityId, Long userId) {
        AuditTestInstance t = test(entityId);
        guard.requireReadable(t.getTenantId(), t.getEngagementId());
        guard.requireCanRecordTestResult(t, userId);
    }

    private AuditTestInstance test(Long runId) {
        AuditTestRun r = runRepo.findById(runId).orElseThrow(() -> new ResourceNotFoundException("AuditTestRun", runId));
        return testRepo.findById(r.getTestInstanceId())
                .orElseThrow(() -> new ResourceNotFoundException("AuditTestInstance", r.getTestInstanceId()));
    }
}
