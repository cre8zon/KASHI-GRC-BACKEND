package com.kashi.grc.audit.controller;

import com.kashi.grc.audit.domain.AuditTest;
import com.kashi.grc.audit.domain.AuditTestEvidenceRequest;
import com.kashi.grc.audit.domain.AuditTestInstance;
import com.kashi.grc.audit.repository.AuditTestEvidenceRequestRepository;
import com.kashi.grc.audit.repository.AuditTestInstanceRepository;
import com.kashi.grc.audit.repository.AuditTestRepository;
import com.kashi.grc.audit.service.ControlAccessGuard;
import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.evidence.domain.EvidenceRequest;
import com.kashi.grc.evidence.service.EvidenceRequestService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * A test's "Evidence needed" — the evidence-library documents it relies on.
 *
 *   GET    /v1/audit/library/tests/{id}/evidence-requests
 *   POST   /v1/audit/library/tests/{id}/evidence-requests        { requestId }
 *   DELETE /v1/audit/library/tests/{id}/evidence-requests/{requestId}
 *   GET    /v1/audit/test-instances/{id}/evidence-needed          readiness in an engagement
 *
 * Platform tests take platform templates; organisation tests take the
 * organisation's own documents or templates. Readiness is live — it reads the
 * documents' status now — and does not change the auditor's conclusion.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Audit test evidence", description = "Evidence-library documents a test needs")
public class AuditTestEvidenceController {

    private final AuditTestRepository                testRepository;
    private final AuditTestInstanceRepository        testInstanceRepository;
    private final AuditTestEvidenceRequestRepository mappingRepository;
    private final EvidenceRequestService             requestService;
    private final ControlAccessGuard                 controlAccessGuard;
    private final UtilityService                     utilityService;
    private final PermissionGate                     permissionGate;

    @GetMapping("/v1/audit/library/tests/{id}/evidence-requests")
    @Operation(summary = "Documents this library test needs")
    public ApiResponse<List<Map<String, Object>>> list(@PathVariable Long id) {
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        AuditTest t = readableTest(id, tenantId);
        List<Long> ids = mappingRepository.findByTestId(t.getId()).stream().map(AuditTestEvidenceRequest::getRequestId).toList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Long rid : ids) {
            EvidenceRequest r;
            try { r = requestService.getReadable(rid, tenantId); } catch (ResourceNotFoundException e) { continue; }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("requestId", r.getId());
            m.put("requestRef", r.getRequestRef());
            m.put("title", r.getTitle());
            m.put("controlCode", r.getControlCode());
            m.put("cadence", r.getCadence().name());
            m.put("isTemplate", r.getTenantId() == null);
            out.add(m);
        }
        return ApiResponse.success(out);
    }

    @PostMapping("/v1/audit/library/tests/{id}/evidence-requests")
    @Transactional
    @Operation(summary = "Add a document this test needs")
    public ApiResponse<Map<String, Object>> add(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditTest t = writableTest(id, ctx.getTenantId());
        Object raw = body.get("requestId");
        if (raw == null || String.valueOf(raw).isBlank()) throw new BusinessException("REQUEST_REQUIRED", "Pick a document.");
        EvidenceRequest r = requestService.getReadable(Long.parseLong(String.valueOf(raw)), ctx.getTenantId());
        if (t.getTenantId() == null && r.getTenantId() != null)
            throw new BusinessException("TEMPLATE_REQUIRED", "A platform test can only need KashiGuard document templates.");
        if (mappingRepository.findByTestIdAndRequestId(t.getId(), r.getId()).isEmpty()) {
            mappingRepository.save(AuditTestEvidenceRequest.builder()
                    .tenantId(t.getTenantId()).testId(t.getId()).requestId(r.getId()).createdBy(ctx.getId()).build());
        }
        return ApiResponse.success(Map.of("testId", t.getId(), "requestId", r.getId()));
    }

    @DeleteMapping("/v1/audit/library/tests/{id}/evidence-requests/{requestId}")
    @Transactional
    @Operation(summary = "Remove a document from what this test needs")
    public ApiResponse<Void> remove(@PathVariable Long id, @PathVariable Long requestId) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditTest t = writableTest(id, ctx.getTenantId());
        mappingRepository.findByTestIdAndRequestId(t.getId(), requestId).ifPresent(mappingRepository::delete);
        return ApiResponse.success(null);
    }

    @GetMapping("/v1/audit/test-instances/{id}/evidence-needed")
    @Operation(summary = "Is this test ready? The documents it needs, their status and what reached this test")
    public ApiResponse<Map<String, Object>> needed(@PathVariable Long id) {
        AuditTestInstance ti = testInstanceRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditTestInstance", id));
        controlAccessGuard.requireReadable(ti.getTenantId(), ti.getEngagementId());
        if (ti.getOriginalTestId() == null) return ApiResponse.success(Map.of("documents", List.of()));
        List<Long> ids = mappingRepository.findByTestId(ti.getOriginalTestId()).stream()
                .map(AuditTestEvidenceRequest::getRequestId).toList();
        if (ids.isEmpty()) return ApiResponse.success(Map.of("documents", List.of()));
        return ApiResponse.success(requestService.evidenceNeeded(id, ids, ti.getTenantId()));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private AuditTest readableTest(Long id, Long tenantId) {
        AuditTest t = testRepository.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditTest", id));
        if (t.getTenantId() != null && !t.getTenantId().equals(tenantId) && !permissionGate.isPlatform())
            throw new ResourceNotFoundException("AuditTest", id);
        return t;
    }

    private AuditTest writableTest(Long id, Long tenantId) {
        AuditTest t = readableTest(id, tenantId);
        if (t.getTenantId() == null) permissionGate.requirePlatform();
        else permissionGate.require("AUDIT_CREATE", "audit:engagement:create", "evidence_request:manage");
        return t;
    }
}
