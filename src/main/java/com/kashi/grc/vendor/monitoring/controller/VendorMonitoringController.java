package com.kashi.grc.vendor.monitoring.controller;

import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.vendor.monitoring.service.VendorMonitoringService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Signals about vendors from free public sources — breaches, exploited vulnerabilities, certificates. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Vendor monitoring")
public class VendorMonitoringController {

    private final VendorMonitoringService service;
    private final com.kashi.grc.vendor.monitoring.service.VendorRatingsService ratingsService;

    // ── the organisation's ratings provider (its own key) ──────────────────

    @GetMapping("/v1/vendors/ratings-settings")
    @Operation(summary = "Ratings provider settings — the key is never returned, only its last four characters")
    public ResponseEntity<ApiResponse<Map<String, Object>>> ratingsSettings() {
        return ResponseEntity.ok(ApiResponse.success(ratingsService.settings()));
    }

    @PutMapping("/v1/vendors/ratings-settings")
    @Operation(summary = "Save provider, key (optional when unchanged), on/off and alert threshold (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> saveRatingsSettings(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(ApiResponse.success(ratingsService.save(body)));
    }

    @DeleteMapping("/v1/vendors/ratings-settings")
    @Operation(summary = "Remove the provider and its key (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Void>> removeRatingsSettings() {
        ratingsService.remove();
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    @PostMapping("/v1/vendors/ratings-settings/test")
    @Operation(summary = "Try the saved key on one domain; nothing is stored (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testRatings(@RequestBody(required = false) Map<String, Object> body) {
        Object d = body == null ? null : body.get("domain");
        return ResponseEntity.ok(ApiResponse.success(ratingsService.test(d == null ? null : String.valueOf(d))));
    }

    @GetMapping("/v1/vendors/{vendorId}/signals")
    @Operation(summary = "Monitoring signals for one vendor")
    public ResponseEntity<ApiResponse<Map<String, Object>>> forVendor(@PathVariable Long vendorId) {
        return ResponseEntity.ok(ApiResponse.success(service.forVendor(vendorId)));
    }

    @GetMapping("/v1/vendors/signals")
    @Operation(summary = "Open signals across the organisation's vendors")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> open() {
        return ResponseEntity.ok(ApiResponse.success(service.open()));
    }

    @PatchMapping("/v1/vendors/signals/{signalId}")
    @Operation(summary = "Acknowledge, dismiss or reopen a signal (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> decide(@PathVariable Long signalId, @RequestBody Map<String, Object> body) {
        Object note = body.get("note");
        return ResponseEntity.ok(ApiResponse.success(service.decide(signalId, String.valueOf(body.get("status")),
                note == null ? null : String.valueOf(note))));
    }

    @PostMapping("/v1/vendors/monitoring/run")
    @Operation(summary = "Check every vendor now, in the background (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> run() {
        return ResponseEntity.ok(ApiResponse.success(service.runNow()));
    }
}
