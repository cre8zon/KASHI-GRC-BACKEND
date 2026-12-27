package com.kashi.grc.vendor.controller;

import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.vendor.service.VendorRiskRubricService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** The organisation's inherent-risk rubric, and each vendor's risk profile under it. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Vendor risk rubric")
public class VendorRiskRubricController {

    private final VendorRiskRubricService rubricService;

    @GetMapping("/v1/vendors/risk-rubric")
    @Operation(summary = "The organisation's risk rubric (or the platform default) and the default for comparison")
    public ResponseEntity<ApiResponse<Map<String, Object>>> get() {
        return ResponseEntity.ok(ApiResponse.success(rubricService.get()));
    }

    @PutMapping("/v1/vendors/risk-rubric")
    @Operation(summary = "Save the organisation's risk rubric (vendor.lifecycle). Scores change on the next recalculation.")
    public ResponseEntity<ApiResponse<Map<String, Object>>> save(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(ApiResponse.success(rubricService.save(body)));
    }

    @DeleteMapping("/v1/vendors/risk-rubric")
    @Operation(summary = "Return to the platform default rubric (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reset() {
        return ResponseEntity.ok(ApiResponse.success(rubricService.reset()));
    }

    @PostMapping("/v1/vendors/risk-rubric/recalculate")
    @Operation(summary = "Re-score every vendor under the current rubric (vendor.lifecycle)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> recalculate() {
        return ResponseEntity.ok(ApiResponse.success(rubricService.recalculateAll()));
    }

    @GetMapping("/v1/vendors/{vendorId}/risk-profile")
    @Operation(summary = "The vendor's inherent risk: score, tier and what each answer contributes")
    public ResponseEntity<ApiResponse<Map<String, Object>>> profile(@PathVariable Long vendorId) {
        return ResponseEntity.ok(ApiResponse.success(rubricService.profile(vendorId)));
    }

    @PutMapping("/v1/vendors/{vendorId}/risk-factors")
    @Operation(summary = "Answer the rubric's yes/no factors for this vendor and re-score it")
    public ResponseEntity<ApiResponse<Map<String, Object>>> factors(@PathVariable Long vendorId,
                                                                    @RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        Map<String, Object> answers = body.get("factors") instanceof Map<?, ?> m ? (Map<String, Object>) m : body;
        return ResponseEntity.ok(ApiResponse.success(rubricService.saveFactors(vendorId, answers)));
    }
}
