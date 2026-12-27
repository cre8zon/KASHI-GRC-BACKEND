package com.kashi.grc.vendor.discovery.controller;

import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.vendor.discovery.service.VendorDiscoveryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

/** Third-party apps in use at the organisation, against its vendor register. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Vendor discovery")
public class VendorDiscoveryController {

    private final VendorDiscoveryService service;

    @GetMapping("/v1/vendors/discovery")
    @Operation(summary = "Discovered apps, with counts per status and the last scan")
    public ResponseEntity<ApiResponse<Map<String, Object>>> list(@RequestParam(required = false) String status) {
        return ResponseEntity.ok(ApiResponse.success(service.list(status)));
    }

    @PostMapping("/v1/vendors/discovery/scan")
    @Operation(summary = "Scan the Google Workspace / Microsoft connectors now (background; vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> scan() {
        return ResponseEntity.ok(ApiResponse.success(service.scanNow()));
    }

    @PostMapping(value = "/v1/vendors/discovery/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Upload a CSV of apps (name, domain, users) — an expense or SSO export (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> upload(@RequestParam("file") MultipartFile file) {
        return ResponseEntity.ok(ApiResponse.success(service.upload(file)));
    }

    @PostMapping("/v1/vendors/discovery/{itemId}/add-vendor")
    @Operation(summary = "Register the app as a vendor — no assessment, nothing sent (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> addVendor(@PathVariable Long itemId) {
        return ResponseEntity.ok(ApiResponse.success(service.addAsVendor(itemId)));
    }

    @PatchMapping("/v1/vendors/discovery/{itemId}")
    @Operation(summary = "Ignore, restore, or link to an existing vendor (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> decide(@PathVariable Long itemId, @RequestBody Map<String, Object> body) {
        Object v = body.get("vendorId");
        Long vendorId = v == null || String.valueOf(v).isBlank() ? null : Long.valueOf(String.valueOf(v));
        return ResponseEntity.ok(ApiResponse.success(service.decide(itemId, String.valueOf(body.get("status")), vendorId)));
    }
}
