package com.kashi.grc.audit.controller;

import com.kashi.grc.audit.domain.AuditControlInstance;
import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.repository.AuditControlInstanceRepository;
import com.kashi.grc.audit.repository.AuditEngagementRepository;
import com.kashi.grc.audit.service.AuditMonitoringService;
import com.kashi.grc.audit.service.ControlAccessGuard;
import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.util.UtilityService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Round 5 — live monitoring, drift, effectiveness split and the evidence appendix.
 *
 *   GET  /v1/audit/engagements/{id}/monitoring
 *   GET  /v1/audit/engagements/{id}/evidence-appendix
 *   POST /v1/audit/control-instances/{id}/drift/acknowledge   { notes }
 *   PUT  /v1/audit/control-instances/{id}/effectiveness       { designResult, operatingResult }
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Audit monitoring", description = "Live monitoring, drift and the evidence appendix")
public class AuditMonitoringController {

    private final AuditMonitoringService         monitoringService;
    private final AuditEngagementRepository      engagementRepo;
    private final AuditControlInstanceRepository controlRepo;
    private final ControlAccessGuard             accessGuard;
    private final UtilityService                 utilityService;
    private final com.kashi.grc.common.security.PermissionGate permissionGate;

    @GetMapping("/v1/audit/engagements/{id}/monitoring")
    @Operation(summary = "Automated checks on this engagement and any drift since conclusion")
    public ApiResponse<Map<String, Object>> monitoring(@PathVariable Long id) {
        return ApiResponse.success(monitoringService.monitoring(readable(id)));
    }

    @GetMapping("/v1/audit/monitoring")
    @Operation(summary = "Organisation-wide monitoring across every open engagement")
    public ApiResponse<Map<String, Object>> organisation() {
        permissionGate.require("AUDIT_VIEW", "audit:engagement:read", "AUDIT_CREATE");
        return ApiResponse.success(monitoringService.organisation(utilityService.getLoggedInDataContext().getTenantId()));
    }

    @GetMapping("/v1/audit/engagements/{id}/evidence-appendix")
    @Operation(summary = "The evidence each control relied on, with SHA-256 fingerprints")
    public ApiResponse<List<Map<String, Object>>> appendix(@PathVariable Long id) {
        return ApiResponse.success(monitoringService.evidenceAppendix(readable(id)));
    }

    @PostMapping("/v1/audit/control-instances/{id}/drift/acknowledge")
    @Operation(summary = "Keep the conclusion despite the drift — a reason is required")
    public ApiResponse<Map<String, Object>> acknowledge(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditControlInstance c = writableControl(id, ctx.getId());
        Object n = body == null ? null : body.get("notes");
        return ApiResponse.success(monitoringService.acknowledgeDrift(c, n == null ? null : String.valueOf(n), ctx.getId()));
    }

    @PutMapping("/v1/audit/control-instances/{id}/effectiveness")
    @Operation(summary = "Record design and operating effectiveness separately")
    public ApiResponse<Map<String, Object>> effectiveness(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditControlInstance c = writableControl(id, ctx.getId());
        AuditEngagement e = engagementRepo.findById(c.getEngagementId())
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", c.getEngagementId()));
        if (e.getStatus() == AuditEngagement.Status.FINAL_REPORT || e.getStatus() == AuditEngagement.Status.CLOSED)
            throw new BusinessException("ENGAGEMENT_LOCKED", "Conclusions cannot change once the final report stage has started.");
        Object d = body.get("designResult"), o = body.get("operatingResult");
        return ApiResponse.success(monitoringService.setEffectiveness(c,
                d == null ? null : String.valueOf(d), o == null ? null : String.valueOf(o)));
    }

    private AuditEngagement readable(Long id) {
        AuditEngagement e = engagementRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));
        accessGuard.requireReadable(e.getTenantId(), e.getId());
        return e;
    }

    private AuditControlInstance writableControl(Long id, Long userId) {
        AuditControlInstance c = controlRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditControlInstance", id));
        accessGuard.requireReadable(c.getTenantId(), c.getEngagementId());
        accessGuard.requireCanRecordResult(c, userId);
        return c;
    }
}
