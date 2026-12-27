package com.kashi.grc.assessment.controller;

import com.kashi.grc.assessment.service.AssessmentAiReviewService;
import com.kashi.grc.common.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * AI review of a vendor assessment's answers — suggestions for the reviewers,
 * never decisions. See AssessmentAiReviewService.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Vendor assessment — AI review")
public class AssessmentAiReviewController {

    private final AssessmentAiReviewService service;

    @GetMapping("/v1/assessments/{assessmentId}/ai-review")
    @Operation(summary = "The latest AI review: progress, summary and per-answer suggestions")
    public ResponseEntity<ApiResponse<Map<String, Object>>> get(@PathVariable Long assessmentId) {
        return ResponseEntity.ok(ApiResponse.success(service.get(assessmentId)));
    }

    @PostMapping("/v1/assessments/{assessmentId}/ai-review")
    @Operation(summary = "Run the AI review in the background (reviewers only)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> start(@PathVariable Long assessmentId) {
        return ResponseEntity.accepted().body(ApiResponse.success(service.start(assessmentId)));
    }
}
