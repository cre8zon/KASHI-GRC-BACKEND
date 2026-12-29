package com.kashi.grc.assessment.controller;

import com.kashi.grc.assessment.service.AssessmentPreviousAnswerService;
import com.kashi.grc.common.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Re-assessment: last time's answers, offered for reuse through the normal answer endpoint. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Assessment — previous answers")
public class AssessmentPreviousAnswerController {

    private final AssessmentPreviousAnswerService service;

    @GetMapping("/v1/assessments/{assessmentId}/previous-answers")
    @Operation(summary = "Answers from the vendor's last completed assessment, matched to this one's questions")
    public ResponseEntity<ApiResponse<Map<String, Object>>> previousAnswers(@PathVariable Long assessmentId) {
        return ResponseEntity.ok(ApiResponse.success(service.previousAnswers(assessmentId)));
    }
}
