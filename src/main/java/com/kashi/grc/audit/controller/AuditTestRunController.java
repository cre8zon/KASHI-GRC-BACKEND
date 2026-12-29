package com.kashi.grc.audit.controller;

import com.kashi.grc.audit.domain.AuditControlInstance;
import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.domain.AuditTest;
import com.kashi.grc.audit.domain.AuditTestInstance;
import com.kashi.grc.audit.repository.AuditControlInstanceRepository;
import com.kashi.grc.audit.repository.AuditEngagementRepository;
import com.kashi.grc.audit.repository.AuditTestInstanceRepository;
import com.kashi.grc.audit.repository.AuditTestRepository;
import com.kashi.grc.audit.service.AuditTestRunService;
import com.kashi.grc.audit.service.ControlAccessGuard;
import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Round 4 — test runs, sampling, attributes and reviewer sign-off.
 *
 *   GET    /v1/audit/test-instances/{id}/fieldwork-runs
 *   POST   /v1/audit/test-instances/{id}/population            { items: [..] } or { text: "one per line" }, sourceNote
 *   POST   /v1/audit/test-instances/{id}/sample                { size }   (blank = suggested)
 *   POST   /v1/audit/test-instances/{id}/fieldwork-runs        { kind: SINGLE|PERIODIC, label }
 *   PUT    /v1/audit/test-instances/{id}/fieldwork-runs/{runId} { result, attributeResults, notes }
 *   POST   /v1/audit/test-instances/{id}/fieldwork-runs/{runId}/clear
 *   DELETE /v1/audit/test-instances/{id}/fieldwork-runs/{runId}
 *   POST   /v1/audit/test-instances/{id}/review-signoff        { notes }  audit:fieldwork:review, not the preparer
 *   POST   /v1/audit/control-instances/{id}/review-signoff     { notes }
 *   GET    /v1/audit/engagements/{id}/pending-review
 *   GET|PUT /v1/audit/library/tests/{id}/attributes            { steps: [{label}] }
 *
 * ("fieldwork-runs", not "runs": /test-instances/{id}/runs is the integration
 * check history from Round 2.)
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Audit test runs", description = "Samples, periodic runs, attributes and reviewer sign-off")
public class AuditTestRunController {

    private final AuditTestRunService            runService;
    private final AuditTestInstanceRepository    testRepo;
    private final AuditControlInstanceRepository controlRepo;
    private final AuditEngagementRepository      engagementRepo;
    private final AuditTestRepository            libraryTestRepo;
    private final ControlAccessGuard             accessGuard;
    private final UtilityService                 utilityService;
    private final PermissionGate                 permissionGate;

    @GetMapping("/v1/audit/test-instances/{id}/fieldwork-runs")
    @Operation(summary = "Population, sample, runs and review state of a test")
    public ApiResponse<Map<String, Object>> view(@PathVariable Long id) {
        return ApiResponse.success(runService.view(readable(id)));
    }

    @PostMapping("/v1/audit/test-instances/{id}/population")
    @Operation(summary = "Set the population to sample from — replaces any earlier one")
    public ApiResponse<Map<String, Object>> population(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditTestInstance t = writable(id, ctx.getId());
        List<String> items = new ArrayList<>();
        if (body.get("items") instanceof List<?> l) l.forEach(o -> items.add(o == null ? null : String.valueOf(o)));
        else if (body.get("text") != null) items.addAll(Arrays.asList(String.valueOf(body.get("text")).split("\\r?\\n")));
        Object note = body.get("sourceNote");
        return ApiResponse.success(runService.setPopulation(t, items, note == null ? null : String.valueOf(note), ctx.getId()));
    }

    @PostMapping("/v1/audit/test-instances/{id}/sample")
    @Operation(summary = "Select the sample at random, with a stored seed")
    public ApiResponse<Map<String, Object>> sample(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditTestInstance t = writable(id, ctx.getId());
        Object s = body == null ? null : body.get("size");
        Integer size = s == null || String.valueOf(s).isBlank() ? null : (int) Double.parseDouble(String.valueOf(s));
        return ApiResponse.success(runService.selectSample(t, size, ctx.getId()));
    }

    @PostMapping("/v1/audit/test-instances/{id}/fieldwork-runs")
    @Operation(summary = "Add a single or periodic run")
    public ApiResponse<Map<String, Object>> addRun(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditTestInstance t = writable(id, ctx.getId());
        return ApiResponse.success(runService.addRun(t, str(body.get("kind")), str(body.get("label")), ctx.getId()));
    }

    @PutMapping("/v1/audit/test-instances/{id}/fieldwork-runs/{runId}")
    @Operation(summary = "Record a run — any attribute not met fails it; the last one derives the test result")
    public ApiResponse<Map<String, Object>> record(@PathVariable Long id, @PathVariable Long runId, @RequestBody Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditTestInstance t = writable(id, ctx.getId());
        return ApiResponse.success(runService.recordRun(t, runId, body, ctx.getId()));
    }

    @PostMapping("/v1/audit/test-instances/{id}/fieldwork-runs/{runId}/clear")
    @Operation(summary = "Clear a run's result")
    public ApiResponse<Map<String, Object>> clear(@PathVariable Long id, @PathVariable Long runId) {
        var ctx = utilityService.getLoggedInDataContext();
        return ApiResponse.success(runService.clearRun(writable(id, ctx.getId()), runId));
    }

    @DeleteMapping("/v1/audit/test-instances/{id}/fieldwork-runs/{runId}")
    @Operation(summary = "Remove a single or periodic run (sample items cannot be removed)")
    public ApiResponse<Map<String, Object>> remove(@PathVariable Long id, @PathVariable Long runId) {
        var ctx = utilityService.getLoggedInDataContext();
        return ApiResponse.success(runService.removeRun(writable(id, ctx.getId()), runId));
    }

    // ── Sign-off ─────────────────────────────────────────────────────────────

    @PostMapping("/v1/audit/test-instances/{id}/review-signoff")
    @Operation(summary = "Reviewer sign-off on a concluded test")
    public ApiResponse<Map<String, Object>> signOffTest(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditTestInstance t = readable(id);
        return ApiResponse.success(runService.signOffTest(t, body == null ? null : str(body.get("notes")), ctx.getId()));
    }

    @PostMapping("/v1/audit/control-instances/{id}/review-signoff")
    @Operation(summary = "Reviewer sign-off on a concluded control")
    public ApiResponse<Map<String, Object>> signOffControl(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditControlInstance c = controlRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditControlInstance", id));
        accessGuard.requireReadable(c.getTenantId(), c.getEngagementId());
        return ApiResponse.success(runService.signOffControl(c, body == null ? null : str(body.get("notes")), ctx.getId()));
    }

    @GetMapping("/v1/audit/engagements/{id}/pending-review")
    @Operation(summary = "Concluded controls and tests still waiting for a reviewer's sign-off")
    public ApiResponse<Map<String, Object>> pendingReview(@PathVariable Long id) {
        AuditEngagement e = engagementRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));
        accessGuard.requireReadable(e.getTenantId(), e.getId());
        Map<String, Object> out = new LinkedHashMap<>(runService.pendingReview(id));
        out.put("required", Boolean.TRUE.equals(e.getReviewSignoffRequired()));
        return ApiResponse.success(out);
    }

    // ── Library test attributes ──────────────────────────────────────────────

    @GetMapping("/v1/audit/library/tests/{id}/attributes")
    @Operation(summary = "What is checked on every sample of this test")
    public ApiResponse<Object> attributes(@PathVariable Long id) {
        AuditTest t = libraryTest(id);
        return ApiResponse.success(runService.attributesOf(t.getStepsJson()));
    }

    @PutMapping("/v1/audit/library/tests/{id}/attributes")
    @Operation(summary = "Set the attributes — engagements already started keep the ones they froze")
    @SuppressWarnings("unchecked")
    public ApiResponse<Object> setAttributes(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        AuditTest t = libraryTest(id);
        if (t.getTenantId() == null) permissionGate.requirePlatform();
        else permissionGate.require("AUDIT_CREATE", "audit:engagement:create");
        List<Map<String, Object>> steps = body.get("steps") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
        return ApiResponse.success(runService.setLibraryAttributes(t, steps));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private AuditTestInstance readable(Long id) {
        AuditTestInstance t = testRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditTestInstance", id));
        accessGuard.requireReadable(t.getTenantId(), t.getEngagementId());
        return t;
    }

    private AuditTestInstance writable(Long id, Long userId) {
        AuditTestInstance t = readable(id);
        accessGuard.requireCanRecordTestResult(t, userId);
        return t;
    }

    private AuditTest libraryTest(Long id) {
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        AuditTest t = libraryTestRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditTest", id));
        if (t.getTenantId() != null && !t.getTenantId().equals(tenantId) && !permissionGate.isPlatform())
            throw new ResourceNotFoundException("AuditTest", id);
        return t;
    }

    private static String str(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }
}
