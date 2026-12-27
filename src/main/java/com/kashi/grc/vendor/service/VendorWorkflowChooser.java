package com.kashi.grc.vendor.service;

import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.domain.VendorTier;
import com.kashi.grc.workflow.domain.Workflow;
import com.kashi.grc.workflow.repository.WorkflowRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * Which workflow a vendor runs when nobody chose one: its tier's workflow,
 * when the tier has one that is still an active VENDOR blueprint the
 * organisation can use. Otherwise callers keep their default (the
 * organisation's own VENDOR workflow, else the global one).
 */
@Service
@RequiredArgsConstructor
public class VendorWorkflowChooser {

    private final VendorTierResolver tierResolver;
    private final WorkflowRepository workflowRepository;

    /** The tier's workflow for this vendor, if it has a usable one. */
    public Optional<Long> forVendor(Vendor v) {
        if (v == null) return Optional.empty();
        return tierResolver.tierOf(v)
                // Only this organisation's tier: the score mapping can point at another tenant's row.
                .filter(t -> v.getTenantId() != null && v.getTenantId().equals(t.getTenantId()))
                .map(VendorTier::getWorkflowId)
                .filter(id -> usable(id, v.getTenantId()));
    }

    /** Validates a workflow chosen for a tier; 0 or null clears. */
    public Long checkedWorkflowId(Long workflowId, Long tenantId) {
        if (workflowId == null || workflowId <= 0) return null;
        if (!usable(workflowId, tenantId)) {
            throw new BusinessException("TIER_WORKFLOW_INVALID",
                    "Choose an active vendor workflow", HttpStatus.BAD_REQUEST);
        }
        return workflowId;
    }

    public String nameOf(Long workflowId) {
        if (workflowId == null) return null;
        return workflowRepository.findById(workflowId).map(Workflow::getName).orElse(null);
    }

    private boolean usable(Long workflowId, Long tenantId) {
        return workflowRepository.findById(workflowId)
                .filter(Workflow::isActive)
                .filter(w -> "VENDOR".equalsIgnoreCase(w.getEntityType()))
                .filter(w -> w.getTenantId() == null || w.getTenantId().equals(tenantId))
                .isPresent();
    }
}
