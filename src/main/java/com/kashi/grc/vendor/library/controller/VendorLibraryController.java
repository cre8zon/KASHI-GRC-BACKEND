package com.kashi.grc.vendor.library.controller;

import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.dto.PaginatedResponse;
import com.kashi.grc.vendor.library.service.VendorLibraryEnrichmentService;
import com.kashi.grc.vendor.library.service.VendorLibraryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * The Vendor Library. Organisations read published entries; the platform
 * maintains them (each write checks for the platform in the service).
 */
@RestController
@RequestMapping("/v1/vendor-library")
@RequiredArgsConstructor
@Tag(name = "Vendor Library")
public class VendorLibraryController {

    private final VendorLibraryService           libraryService;
    private final VendorLibraryEnrichmentService enrichmentService;

    @GetMapping
    @Operation(summary = "List library vendors — published ones for organisations, all for the platform")
    public ResponseEntity<ApiResponse<PaginatedResponse<Map<String, Object>>>> list(@RequestParam Map<String, String> params) {
        return ResponseEntity.ok(ApiResponse.success(libraryService.list(params)));
    }

    @GetMapping("/network-candidates")
    @Operation(summary = "Platform: organisations with a published trust centre, to link an entry to")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> networkCandidates(@RequestParam(required = false) String search) {
        return ResponseEntity.ok(ApiResponse.success(libraryService.networkCandidates(search)));
    }

    @GetMapping("/{id}")
    @Operation(summary = "One library vendor")
    public ResponseEntity<ApiResponse<Map<String, Object>>> get(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.success(libraryService.get(id)));
    }

    @PostMapping
    @Operation(summary = "Platform: add a vendor to the library (as a draft)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(ApiResponse.success(libraryService.create(body)));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Platform: edit a library vendor's public facts")
    public ResponseEntity<ApiResponse<Map<String, Object>>> update(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(ApiResponse.success(libraryService.update(id, body)));
    }

    @PatchMapping("/{id}/status")
    @Operation(summary = "Platform: publish, retire or return to draft")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(ApiResponse.success(libraryService.changeStatus(id, String.valueOf(body.get("status")))));
    }

    @PutMapping("/{id}/network")
    @Operation(summary = "Platform: link the entry to the KashiGuard organisation that is this vendor (tenantId null unlinks)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> network(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        Object raw = body.get("tenantId");
        Long tenantId = raw == null || String.valueOf(raw).isBlank() ? null : Long.valueOf(String.valueOf(raw));
        return ResponseEntity.ok(ApiResponse.success(libraryService.setNetworkTenant(id, tenantId)));
    }

    @PostMapping("/{id}/enrich")
    @Operation(summary = "Platform: read the vendor's public pages and propose field values (runs in the background)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> enrich(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.success(enrichmentService.start(id)));
    }

    @PostMapping("/{id}/proposal/apply")
    @Operation(summary = "Platform: copy chosen proposed fields onto the entry")
    public ResponseEntity<ApiResponse<Map<String, Object>>> applyProposal(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<String> fields = body.get("fields") instanceof List<?> l ? (List<String>) l : null;
        return ResponseEntity.ok(ApiResponse.success(enrichmentService.apply(id, fields)));
    }

    @DeleteMapping("/{id}/proposal")
    @Operation(summary = "Platform: discard the proposal")
    public ResponseEntity<ApiResponse<Void>> discardProposal(@PathVariable Long id) {
        enrichmentService.discard(id);
        return ResponseEntity.ok(ApiResponse.success(null));
    }
}
