package com.kashi.grc.vendor.controller;

import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.vendor.service.VendorAssessmentStartService;
import com.kashi.grc.vendor.service.VendorCertificateService;
import com.kashi.grc.vendor.service.VendorImportService;
import com.kashi.grc.vendor.service.VendorReassessmentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Vendor life cycle beyond onboarding: bulk import, starting assessments for a
 * selection, the re-assessment due list, and SOC 2 / ISO 27001 certificates.
 *
 * Permissions are checked in the services (vendor.lifecycle to change things),
 * so every entry point — this controller, a future module action — gets the
 * same rule.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Vendor life cycle")
public class VendorLifecycleController {

    private final VendorImportService          importService;
    private final VendorAssessmentStartService startService;
    private final VendorReassessmentService    reassessmentService;
    private final VendorCertificateService     certificateService;
    private final UtilityService               utilityService;
    private final com.kashi.grc.vendor.service.VendorOverviewService overviewService;
    private final com.kashi.grc.vendor.service.VendorWorkflowChooser workflowChooser;
    private final com.kashi.grc.vendor.service.VendorTierResolver    tierResolver;
    private final com.kashi.grc.vendor.repository.VendorRepository   vendorRepository;

    // ── the tier's workflow ───────────────────────────────────────────────

    @GetMapping("/v1/vendors/{vendorId}/suggested-workflow")
    @Operation(summary = "The workflow the vendor's tier names, for the Start workflow dialog to pre-select")
    public ResponseEntity<ApiResponse<Map<String, Object>>> suggestedWorkflow(@PathVariable Long vendorId) {
        com.kashi.grc.usermanagement.domain.User me = utilityService.getLoggedInDataContext();
        com.kashi.grc.vendor.domain.Vendor v = vendorRepository.findByIdAndTenantIdAndIsDeletedFalse(vendorId, me.getTenantId())
                .filter(x -> me.getVendorId() == null || me.getVendorId().equals(x.getId()))
                .orElseThrow(() -> new com.kashi.grc.common.exception.ResourceNotFoundException("Vendor", vendorId));
        Map<String, Object> out = new java.util.HashMap<>();
        workflowChooser.forVendor(v).ifPresent(id -> {
            out.put("workflowId", id);
            out.put("workflowName", workflowChooser.nameOf(id));
        });
        tierResolver.tierOf(v).ifPresent(t -> out.put("tierName", t.getTierName()));
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    // ── overview ──────────────────────────────────────────────────────────

    @GetMapping("/v1/vendors/overview")
    @Operation(summary = "Vendor programme at a glance — review progress by risk, overdue, DPA, owners, certificates")
    public ResponseEntity<ApiResponse<Map<String, Object>>> overview() {
        return ResponseEntity.ok(ApiResponse.success(overviewService.overview()));
    }

    // ── bulk import ───────────────────────────────────────────────────────

    @GetMapping("/v1/vendors/import/template")
    @Operation(summary = "CSV template for the bulk vendor import")
    public ResponseEntity<byte[]> importTemplate() {
        byte[] body = importService.templateCsv().getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"kashiguard-vendor-import.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(body);
    }

    @PostMapping(value = "/v1/vendors/import/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Check a vendor spreadsheet without importing anything — every row's outcome")
    public ResponseEntity<ApiResponse<Map<String, Object>>> previewImport(@RequestParam("file") MultipartFile file) {
        return ResponseEntity.ok(ApiResponse.success(importService.preview(file)));
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping(value = "/v1/vendors/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Register vendors from a spreadsheet: risk-scored and tiered, no assessment started, no email sent")
    public ResponseEntity<ApiResponse<Map<String, Object>>> importVendors(@RequestParam("file") MultipartFile file) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(importService.importFile(file)));
    }

    // ── starting assessments ──────────────────────────────────────────────

    @PostMapping("/v1/vendors/start-assessments")
    @Operation(summary = "Start the assessment for one or more registered vendors (runs in the background)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> startAssessments(@RequestBody Map<String, List<Long>> body) {
        return ResponseEntity.accepted().body(ApiResponse.success(
                startService.start(body == null ? List.of() : body.get("vendorIds"))));
    }

    // ── re-assessment ─────────────────────────────────────────────────────

    @GetMapping("/v1/vendors/reassessments")
    @Operation(summary = "Vendors due or overdue for re-assessment, and vendors never assessed")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reassessments(
            @RequestParam(defaultValue = "30") int withinDays) {
        if (utilityService.getLoggedInDataContext().getVendorId() != null) {
            throw new BusinessException("ACCESS_DENIED", "Not available to vendor users.", HttpStatus.FORBIDDEN);
        }
        return ResponseEntity.ok(ApiResponse.success(reassessmentService.dueList(withinDays)));
    }

    // ── certificates ──────────────────────────────────────────────────────

    @GetMapping("/v1/vendors/{vendorId}/certificates")
    @Operation(summary = "SOC 2 reports and ISO 27001 certificates on file for a vendor")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> certificates(@PathVariable Long vendorId) {
        return ResponseEntity.ok(ApiResponse.success(certificateService.list(vendorId)));
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/v1/vendors/{vendorId}/certificates")
    @Operation(summary = "Add a certificate (file uploaded through the document pipeline first)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> addCertificate(
            @PathVariable Long vendorId, @RequestBody VendorCertificateService.CertificateRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(certificateService.add(vendorId, req)));
    }

    @DeleteMapping("/v1/vendors/{vendorId}/certificates/{certificateId}")
    @Operation(summary = "Remove a certificate")
    public ResponseEntity<ApiResponse<Void>> removeCertificate(@PathVariable Long vendorId, @PathVariable Long certificateId) {
        certificateService.remove(vendorId, certificateId);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    @GetMapping("/v1/vendors/{vendorId}/certificate-status")
    @Operation(summary = "What the vendor's tier requires (SOC 2 / ISO 27001) and whether each is met")
    public ResponseEntity<ApiResponse<Map<String, Object>>> certificateStatus(@PathVariable Long vendorId) {
        return ResponseEntity.ok(ApiResponse.success(certificateService.requirementStatus(vendorId)));
    }
}
