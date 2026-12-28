package com.kashi.grc.audit.resolver;

import com.kashi.grc.audit.repository.AuditTestInstanceRepository;
import com.kashi.grc.audit.repository.AuditTestRunRepository;
import com.kashi.grc.evidence.service.EvidenceTagResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * A file uploaded to one sample or run is registered as evidence (so it counts
 * for the test's evidence check and appears in the report appendix) but is
 * never reused elsewhere: it is about that one sampled item, so no tag.
 */
@Component
@RequiredArgsConstructor
public class AuditTestRunTagResolver implements EvidenceTagResolver {

    private final AuditTestRunRepository      runRepo;
    private final AuditTestInstanceRepository testRepo;

    @Override
    public String entityType() {
        return "AUDIT_TEST_RUN";
    }

    @Override
    public String resolveTag(Long entityId, Long tenantId) {
        return null;
    }

    @Override
    public String resolveLabel(Long entityId, Long tenantId) {
        return runRepo.findById(entityId).map(r -> {
            String ref = testRepo.findById(r.getTestInstanceId()).map(t -> t.getTestRefSnapshot()).orElse(null);
            return (ref == null ? "" : ref + " · ") + r.getLabel();
        }).orElse(null);
    }
}
