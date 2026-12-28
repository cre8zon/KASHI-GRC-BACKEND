package com.kashi.grc.audit.controller;

import com.kashi.grc.audit.domain.AuditControlInstance;
import com.kashi.grc.audit.domain.AuditControlRetest;
import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.domain.AuditFinding;
import com.kashi.grc.audit.domain.AuditTestInstance;
import com.kashi.grc.audit.repository.AuditControlInstanceRepository;
import com.kashi.grc.audit.repository.AuditControlRetestRepository;
import com.kashi.grc.audit.repository.AuditEngagementRepository;
import com.kashi.grc.audit.repository.AuditFindingRepository;
import com.kashi.grc.audit.repository.AuditTestInstanceRepository;
import com.kashi.grc.audit.service.AuditPeriodService;
import com.kashi.grc.audit.service.ControlAccessGuard;
import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.usermanagement.repository.UserRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Audit period, retests and automated run history.
 *
 *   GET  /v1/audit/control-instances/{id}/period-evidence   each evidence link: in / before / after the period
 *   GET  /v1/audit/test-instances/{id}/period-evidence
 *   GET  /v1/audit/test-instances/{id}/runs?from&to          automated runs across the period, failure windows
 *   GET  /v1/audit/test-instances/{id}/runs.csv              same, as a CSV work paper with raw payloads
 *   GET  /v1/audit/control-instances/{id}/retests
 *   POST /v1/audit/control-instances/{id}/retests            { result: EFFECTIVE|INEFFECTIVE, notes, findingId? }
 *   GET  /v1/audit/engagements/{id}/retests                  every retest in the engagement (report)
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Audit period", description = "Audit period, retests and automated run history")
public class AuditPeriodController {

    private final AuditControlInstanceRepository controlRepo;
    private final AuditTestInstanceRepository    testRepo;
    private final AuditEngagementRepository      engagementRepo;
    private final AuditFindingRepository         findingRepo;
    private final AuditControlRetestRepository   retestRepo;
    private final AuditPeriodService             periodService;
    private final ControlAccessGuard             controlAccessGuard;
    private final UtilityService                 utilityService;
    private final UserRepository                 userRepository;

    // ── Evidence position in the period ──────────────────────────────────────

    @GetMapping("/v1/audit/control-instances/{id}/period-evidence")
    @Operation(summary = "The engagement's audit period and, for each evidence link on this control, whether it is in, before or after it")
    public ApiResponse<Map<String, Object>> controlPeriodEvidence(@PathVariable Long id) {
        AuditControlInstance c = readableControl(id);
        return ApiResponse.success(periodService.linkPositions(c.getEngagementId(), c.getTenantId(), "AUDIT_CONTROL_INSTANCE", List.of(id)));
    }

    @GetMapping("/v1/audit/test-instances/{id}/period-evidence")
    @Operation(summary = "The engagement's audit period and, for each evidence link on this test, whether it is in, before or after it")
    public ApiResponse<Map<String, Object>> testPeriodEvidence(@PathVariable Long id) {
        AuditTestInstance t = readableTest(id);
        return ApiResponse.success(periodService.linkPositions(t.getEngagementId(), t.getTenantId(), "AUDIT_TEST_INSTANCE", List.of(id)));
    }

    // ── Automated run history ────────────────────────────────────────────────

    @GetMapping("/v1/audit/test-instances/{id}/runs")
    @Operation(summary = "Every run of this test's automated check in the period: counts, failure windows, runs")
    public ApiResponse<Map<String, Object>> runs(@PathVariable Long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        AuditTestInstance t = readableTest(id);
        return ApiResponse.success(periodService.runHistory(t.getEngagementId(), t.getTenantId(), t.getAutomationKeySnapshot(), from, to));
    }

    @GetMapping("/v1/audit/test-instances/{id}/runs.csv")
    @Operation(summary = "The run history as a CSV work paper, with each run's raw result")
    public ResponseEntity<byte[]> runsCsv(@PathVariable Long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        AuditTestInstance t = readableTest(id);
        String csv = periodService.runHistoryCsv(t.getEngagementId(), t.getTenantId(), t.getAutomationKeySnapshot(), from, to);
        String name = "runs-" + (t.getTestRefSnapshot() != null ? t.getTestRefSnapshot() : "test-" + id) + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name.replaceAll("[^A-Za-z0-9._-]", "_") + "\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    // ── Retests ──────────────────────────────────────────────────────────────

    @GetMapping("/v1/audit/control-instances/{id}/retests")
    @Operation(summary = "Retests recorded on this control after its deficiency was fixed")
    public ApiResponse<List<Map<String, Object>>> retests(@PathVariable Long id) {
        AuditControlInstance c = readableControl(id);
        return ApiResponse.success(view(retestRepo.findByControlInstanceIdAndTenantIdOrderByRetestedAtDesc(id, c.getTenantId())));
    }

    @GetMapping("/v1/audit/engagements/{id}/retests")
    @Operation(summary = "Every retest in this engagement")
    public ApiResponse<List<Map<String, Object>>> engagementRetests(@PathVariable Long id) {
        AuditEngagement e = engagementRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));
        controlAccessGuard.requireReadable(e.getTenantId(), e.getId());
        return ApiResponse.success(view(retestRepo.findByEngagementIdAndTenantIdOrderByRetestedAtDesc(id, e.getTenantId())));
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/v1/audit/control-instances/{id}/retests")
    @Transactional
    @Operation(summary = "Record a retest after the control's deficiency was fixed. The original conclusion is kept.")
    public ResponseEntity<ApiResponse<Map<String, Object>>> addRetest(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        AuditControlInstance c = controlRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditControlInstance", id));
        controlAccessGuard.requireReadable(c.getTenantId(), c.getEngagementId());
        controlAccessGuard.requireCanRecordResult(c, ctx.getId());

        AuditEngagement e = engagementRepo.findById(c.getEngagementId())
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", c.getEngagementId()));
        if (e.getStatus() == AuditEngagement.Status.CLOSED || e.getStatus() == AuditEngagement.Status.CANCELLED)
            throw new BusinessException("ENGAGEMENT_CLOSED", "This engagement is closed; retests can no longer be recorded.");
        if (c.getTestResult() != AuditControlInstance.TestResult.INEFFECTIVE
                && c.getTestResult() != AuditControlInstance.TestResult.PARTIALLY_EFFECTIVE)
            throw new BusinessException("RETEST_NOT_NEEDED",
                    "Only a control concluded Ineffective or Partially effective can be retested.");

        String raw = body.get("result") == null ? "" : body.get("result").toString().trim().toUpperCase(Locale.ROOT);
        AuditControlInstance.TestResult result;
        if ("EFFECTIVE".equals(raw)) result = AuditControlInstance.TestResult.EFFECTIVE;
        else if ("INEFFECTIVE".equals(raw)) result = AuditControlInstance.TestResult.INEFFECTIVE;
        else throw new BusinessException("RETEST_RESULT_INVALID", "A retest result is Effective or Ineffective.");

        String notes = body.get("notes") == null ? "" : body.get("notes").toString().trim();
        if (notes.isEmpty())
            throw new BusinessException("RETEST_NOTES_REQUIRED", "Describe what was retested and how — the report quotes it.");

        Long findingId = null;
        if (body.get("findingId") != null && !body.get("findingId").toString().isBlank()) {
            findingId = Long.parseLong(body.get("findingId").toString());
            AuditFinding f = findingRepo.findById(findingId)
                    .orElseThrow(() -> new BusinessException("FINDING_NOT_FOUND", "That finding was not found."));
            if (!Objects.equals(f.getEngagementId(), c.getEngagementId())
                    || (f.getControlInstanceId() != null && !f.getControlInstanceId().equals(id)))
                throw new BusinessException("FINDING_MISMATCH", "That finding belongs to a different control.");
        }

        AuditControlRetest r = retestRepo.save(AuditControlRetest.builder()
                .tenantId(c.getTenantId())
                .engagementId(c.getEngagementId())
                .controlInstanceId(id)
                .findingId(findingId)
                .result(result)
                .retestedAt(LocalDateTime.now())
                .retestedBy(ctx.getId())
                .notes(notes)
                .build());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(view(List.of(r)).get(0)));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private AuditControlInstance readableControl(Long id) {
        AuditControlInstance c = controlRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditControlInstance", id));
        controlAccessGuard.requireReadable(c.getTenantId(), c.getEngagementId());
        return c;
    }

    private AuditTestInstance readableTest(Long id) {
        AuditTestInstance t = testRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("AuditTestInstance", id));
        controlAccessGuard.requireReadable(t.getTenantId(), t.getEngagementId());
        return t;
    }

    private List<Map<String, Object>> view(List<AuditControlRetest> list) {
        Set<Long> userIds = new HashSet<>();
        list.forEach(r -> userIds.add(r.getRetestedBy()));
        Map<Long, String> names = new HashMap<>();
        userRepository.findAllById(userIds).forEach(u -> names.put(u.getId(),
                ((u.getFirstName() == null ? "" : u.getFirstName()) + " " + (u.getLastName() == null ? "" : u.getLastName())).trim()));
        List<Map<String, Object>> out = new ArrayList<>();
        for (AuditControlRetest r : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("controlInstanceId", r.getControlInstanceId());
            m.put("findingId", r.getFindingId());
            m.put("result", r.getResult().name());
            m.put("retestedAt", r.getRetestedAt());
            m.put("retestedBy", r.getRetestedBy());
            m.put("retestedByName", names.getOrDefault(r.getRetestedBy(), null));
            m.put("notes", r.getNotes());
            out.add(m);
        }
        return out;
    }
}
