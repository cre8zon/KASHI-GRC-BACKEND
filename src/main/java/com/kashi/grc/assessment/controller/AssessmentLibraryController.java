package com.kashi.grc.assessment.controller;

import com.kashi.grc.assessment.domain.*;
import com.kashi.grc.assessment.dto.request.*;
import com.kashi.grc.assessment.dto.response.*;
import com.kashi.grc.assessment.repository.*;
import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.dto.CsvImportResult;
import com.kashi.grc.common.dto.PaginatedResponse;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.repository.DbRepository;
import com.kashi.grc.common.service.CsvImportService;
import com.kashi.grc.common.util.UtilityService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.persistence.criteria.Predicate;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Library management: options, questions, sections.
 *
 * All entities here are pure reusable library items.
 * There are NO foreign keys (question_id on option, section_id on question, etc.).
 * Relationships are stored in join tables:
 *   option ↔ question  via question_option_mappings
 *   question ↔ section via section_question_mappings
 *   section ↔ template via template_section_mappings
 *
 * Zero duplication: one option row can map to many questions.
 * One question row can map to many sections.
 */
@Slf4j
@RestController
@RequestMapping("/v1/assessment-library")
@Tag(name = "Assessment Library", description = "Reusable options, questions, and sections")
@RequiredArgsConstructor
public class AssessmentLibraryController {

    private final AssessmentQuestionOptionRepository optionRepository;
    private final AssessmentQuestionRepository       questionRepository;
    private final AssessmentSectionRepository        sectionRepository;
    private final QuestionOptionMappingRepository    questionOptionMappingRepository;
    private final SectionQuestionMappingRepository   sectionQuestionMappingRepository;
    private final TemplateSectionMappingRepository   templateSectionMappingRepository;
    private final DbRepository                       dbRepository;
    private final UtilityService                     utilityService;
    private final CsvImportService                   csvImportService;
    private final com.kashi.grc.common.service.SoftDeleteService softDelete;

    // ═══════════════════════════════════════════════════════════
    // OPTIONS
    // ═══════════════════════════════════════════════════════════

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/options")
    @Operation(summary = "Create a reusable response option")
    public ResponseEntity<ApiResponse<OptionResponse>> createOption(
            @Valid @RequestBody OptionCreateRequest req) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[LIBRARY] Creating option | tenantId={} | value=\"{}\" | score={}",
                tenantId, req.getOptionValue(), req.getScore());

        AssessmentQuestionOption opt = AssessmentQuestionOption.builder()
                .tenantId(tenantId).optionValue(req.getOptionValue()).score(req.getScore())
                .build();
        optionRepository.save(opt);
        log.info("[LIBRARY] Option created | id={}", opt.getId());

        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(toOptionResponse(opt)));
    }

    @PutMapping("/options/{optionId}")
    @Operation(summary = "Update a library option value or score")
    public ResponseEntity<ApiResponse<OptionResponse>> updateOption(
            @PathVariable Long optionId, @RequestBody OptionCreateRequest req) {

        // An empty body was a silent 200 no-op (test report F-11).
        if ((req.getOptionValue() == null || req.getOptionValue().isBlank()) && req.getScore() == null)
            throw new com.kashi.grc.common.exception.BusinessException("NOTHING_TO_UPDATE",
                    "The request has none of the fields this update accepts.",
                    HttpStatus.UNPROCESSABLE_ENTITY);
        log.info("[LIBRARY] Updating option | id={}", optionId);
        AssessmentQuestionOption opt = optionRepository.findById(optionId)
                .orElseThrow(() -> new ResourceNotFoundException("Option", optionId));

        if (req.getOptionValue() != null && !req.getOptionValue().isBlank()) opt.setOptionValue(req.getOptionValue());
        if (req.getScore() != null) opt.setScore(req.getScore());
        optionRepository.save(opt);
        log.info("[LIBRARY] Option updated | id={}", optionId);

        return ResponseEntity.ok(ApiResponse.success(toOptionResponse(opt)));
    }

    @DeleteMapping("/options/{optionId}")
    @Transactional
    @Operation(summary = "Delete a library option — removes all question-option mappings")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteOption(
            @PathVariable Long optionId,
            @RequestParam(required = false) String reason) {

        log.info("[LIBRARY] Deleting option | id={}", optionId);
        optionRepository.findById(optionId)
                .orElseThrow(() -> new ResourceNotFoundException("Option", optionId));

        // The mappings stay. They record which questions offered this option,
        // which is what makes a historic answer readable; removing them left
        // every past response pointing at a score nobody could account for.
        // @SQLRestriction keeps the option itself out of every list and picker.
        int mappings = questionOptionMappingRepository.findByOptionId(optionId).size();

        var option = optionRepository.findById(optionId).orElseThrow();
        softDelete.mark(option, reason);
        optionRepository.save(option);
        log.info("[LIBRARY] Option retired | id={} | {} mappings kept | reason=\"{}\"",
                optionId, mappings, reason);

        return ResponseEntity.ok(ApiResponse.success(Map.of("deleted", true, "optionId", optionId)));
    }

    @GetMapping("/options")
    @Operation(summary = "List library options — paginated, searchable")
    public ResponseEntity<ApiResponse<PaginatedResponse<OptionResponse>>> listOptions(
            @RequestParam Map<String, String> allParams) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.debug("[LIBRARY] Listing options | isSystem={} | tenantId={}", isSystem, tenantId);

        return ResponseEntity.ok(ApiResponse.success(dbRepository.findAll(
                AssessmentQuestionOption.class, utilityService.getpageDetails(allParams),
                (cb, root) -> {
                    List<Predicate> preds = new ArrayList<>();
                    if (!isSystem) preds.add(cb.or(
                            cb.isNull(root.get("tenantId")),
                            cb.equal(root.get("tenantId"), tenantId)));
                    return preds;
                },
                (cb, root) -> Map.of("optionvalue", root.get("optionValue")),
                this::toOptionResponse)));
    }

    // ═══════════════════════════════════════════════════════════
    // QUESTIONS
    // ═══════════════════════════════════════════════════════════

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/questions")
    @Transactional
    @Operation(summary = "Create a library question and link options via join table")
    public ResponseEntity<ApiResponse<LibraryQuestionResponse>> createQuestion(
            @Valid @RequestBody LibraryQuestionCreateRequest req) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[LIBRARY] Creating question | tenantId={} | type={}", tenantId, req.getResponseType());

        AssessmentQuestion q = AssessmentQuestion.builder()
                .tenantId(tenantId).questionText(req.getQuestionText())
                .responseType(req.getResponseType())
                // questionTag is the KashiGuard category label — null = untagged, guard skips it
                .questionTag(req.getQuestionTag())
                // Null on create means "not supplied", and the honest default
                // for a question nobody marked is that it needs no document.
                .requiresEvidence(Boolean.TRUE.equals(req.getRequiresEvidence()))
                .build();
        questionRepository.save(q);
        log.info("[LIBRARY] Question saved | id={}", q.getId());

        int linked = linkOptionsToQuestion(q.getId(), req.getOptionIds());
        log.info("[LIBRARY] Linked {} options to question id={}", linked, q.getId());

        return ResponseEntity.status(HttpStatus.CREATED).body(
                ApiResponse.success(toLibraryQuestionResponse(q, linked)));
    }

    @PutMapping("/questions/{questionId}")
    @Transactional
    @Operation(summary = "Update a library question — re-links options if provided")
    public ResponseEntity<ApiResponse<LibraryQuestionResponse>> updateQuestion(
            @PathVariable Long questionId, @RequestBody LibraryQuestionCreateRequest req) {

        // An empty body {} reached the tag rule below with questionTag == null
        // and CLEARED the question's tag — silently dropping it from guard
        // evaluation (test report F-11). Every screen sends questionText, so a
        // body with none of the fields is refused instead.
        if (req.getQuestionText() == null && req.getResponseType() == null && req.getQuestionTag() == null
                && req.getRequiresEvidence() == null && (req.getOptionIds() == null || req.getOptionIds().isEmpty()))
            throw new com.kashi.grc.common.exception.BusinessException("NOTHING_TO_UPDATE",
                    "The request has none of the fields this update accepts.",
                    HttpStatus.UNPROCESSABLE_ENTITY);
        log.info("[LIBRARY] Updating question | id={}", questionId);
        AssessmentQuestion q = questionRepository.findById(questionId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentQuestion", questionId));

        if (req.getQuestionText() != null && !req.getQuestionText().isBlank()) q.setQuestionText(req.getQuestionText());
        if (req.getResponseType() != null && !req.getResponseType().isBlank()) q.setResponseType(req.getResponseType());
        // Allow explicit null to clear the tag (untagging the question removes it from guard evaluation)
        // Allow a new tag string to re-tag the question for a different category
        // NOTE: changing the tag here does NOT affect already-instantiated assessment instances —
        // those have their own questionTagSnapshot which is frozen at instantiation time.
        if (req.getQuestionTag() != null || q.getQuestionTag() != null) {
            q.setQuestionTag(req.getQuestionTag());  // null clears the tag intentionally
        }
        // Only when supplied. Unlike the tag above there is no "clear it"
        // gesture to preserve — false IS the cleared state, and it arrives as
        // an explicit false from any screen that renders the toggle. A caller
        // that omits the field keeps whatever the question had.
        //
        // Same freeze rule as the tag: changing this does NOT reach an
        // already-instantiated assessment, which carries its own
        // requiresEvidence snapshot from instantiation time.
        if (req.getRequiresEvidence() != null) {
            q.setRequiresEvidence(req.getRequiresEvidence());
        }
        questionRepository.save(q);

        int linked = questionOptionMappingRepository.findByQuestionIdOrderByOrderNo(questionId).size();
        if (req.getOptionIds() != null && !req.getOptionIds().isEmpty()) {
            // Only clear and re-link when a non-empty list is explicitly provided.
            // null  → caller didn't touch options — leave them as-is.
            // []    → empty list is treated the same as null (no-op) to prevent
            //         accidental option loss when the frontend sends before the
            //         linked-options query has resolved.
            log.info("[LIBRARY] Re-linking options for question id={}", questionId);
            questionOptionMappingRepository.deleteByQuestionId(questionId);
            linked = linkOptionsToQuestion(questionId, req.getOptionIds());
        }

        log.info("[LIBRARY] Question updated | id={} | optionsLinked={}", questionId, linked);
        return ResponseEntity.ok(ApiResponse.success(toLibraryQuestionResponse(q, linked)));
    }

    @DeleteMapping("/questions/{questionId}")
    @Transactional
    @Operation(summary = "Delete a library question — removes all its mappings")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteQuestion(
            @PathVariable Long questionId,
            @RequestParam(required = false) String reason) {

        log.info("[LIBRARY] Deleting question | id={}", questionId);
        questionRepository.findById(questionId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentQuestion", questionId));

        int optMappings = questionOptionMappingRepository.findByQuestionIdOrderByOrderNo(questionId).size();
        int secMappings = sectionQuestionMappingRepository.findByQuestionId(questionId).size();
        // Mappings kept, for the reason above: a template built on this
        // question used to lose it outright, with nothing left to say a
        // question had ever stood there.
        log.info("[LIBRARY] Retiring question id={} | {} option-mappings and {} section-mappings kept",
                questionId, optMappings, secMappings);

        var question = questionRepository.findById(questionId).orElseThrow();
        softDelete.mark(question, reason);
        questionRepository.save(question);
        log.info("[LIBRARY] Question retired | id={} | reason=\"{}\"", questionId, reason);

        return ResponseEntity.ok(ApiResponse.success(Map.of("deleted", true, "questionId", questionId)));
    }

    @GetMapping("/questions")
    @Operation(summary = "List library questions — paginated, filterable by response type")
    public ResponseEntity<ApiResponse<PaginatedResponse<LibraryQuestionResponse>>> listQuestions(
            @RequestParam Map<String, String> allParams) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.debug("[LIBRARY] Listing questions | isSystem={} | tenantId={}", isSystem, tenantId);

        return ResponseEntity.ok(ApiResponse.success(dbRepository.findAll(
                AssessmentQuestion.class, utilityService.getpageDetails(allParams),
                (cb, root) -> {
                    List<Predicate> preds = new ArrayList<>();
                    if (!isSystem) preds.add(cb.or(
                            cb.isNull(root.get("tenantId")),
                            cb.equal(root.get("tenantId"), tenantId)));
                    return preds;
                },
                (cb, root) -> Map.of("questiontext", root.get("questionText"),
                        "responsetype", root.get("responseType")),
                q -> toLibraryQuestionResponse(q,
                        questionOptionMappingRepository.findByQuestionIdOrderByOrderNo(q.getId()).size()))));
    }

    // ── Add these methods inside AssessmentLibraryController ─────────────────

    // ── GET linked options for a question ─────────────────────────
    @GetMapping("/questions/{questionId}/options")
    @Operation(summary = "Get all options linked to a specific library question")
    public ResponseEntity<ApiResponse<List<OptionResponse>>> getQuestionOptions(
            @PathVariable Long questionId) {

        log.debug("[LIBRARY] Fetching linked options for question id={}", questionId);
        questionRepository.findById(questionId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentQuestion", questionId));

        List<OptionResponse> options = questionOptionMappingRepository
                .findByQuestionIdOrderByOrderNo(questionId).stream()
                .flatMap(qom -> optionRepository.findById(qom.getOptionId())
                        .map(o -> OptionResponse.builder()
                                .optionId(o.getId())
                                .optionValue(o.getOptionValue())
                                .score(o.getScore())
                                .build())
                        .stream())
                .toList();

        log.debug("[LIBRARY] Found {} linked options for question id={}", options.size(), questionId);
        return ResponseEntity.ok(ApiResponse.success(options));
    }

    // ── Bulk delete questions ──────────────────────────────────────
    @DeleteMapping("/questions/bulk")
    @Transactional
    @Operation(summary = "Delete multiple library questions by ID list")
    public ResponseEntity<ApiResponse<Map<String, Object>>> bulkDeleteQuestions(
            @RequestBody List<Long> questionIds,
            @RequestParam(required = false) String reason) {

        if (questionIds == null || questionIds.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(Map.of("deleted", 0, "skipped", 0, "requested", 0)));
        }
        log.info("[LIBRARY] Bulk deleting {} questions", questionIds.size());

        // Filter to only IDs that actually exist — avoids silent skips and keeps the
        // response accurate without N individual existsById round-trips.
        List<Long> existing = questionRepository.findAllById(questionIds)
                .stream().map(q -> q.getId()).toList();
        int skipped = questionIds.size() - existing.size();

        if (!existing.isEmpty()) {
            // 3 bulk DELETE WHERE IN queries instead of N×5 individual queries.
            // For 100 questions this cuts ~500 DB round-trips down to 3.
            // One saveAll rather than N saves, keeping the bulk path's point.
            var rows = questionRepository.findAllById(existing);
            rows.forEach(q -> softDelete.mark(q, reason));
            questionRepository.saveAll(rows);
        }

        log.info("[LIBRARY] Bulk delete questions complete | deleted={} | skipped={}", existing.size(), skipped);
        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "deleted", existing.size(), "skipped", skipped, "requested", questionIds.size())));
    }

    // ── Bulk delete options ────────────────────────────────────────
    @DeleteMapping("/options/bulk")
    @Transactional
    @Operation(summary = "Delete multiple library options by ID list")
    public ResponseEntity<ApiResponse<Map<String, Object>>> bulkDeleteOptions(
            @RequestBody List<Long> optionIds,
            @RequestParam(required = false) String reason) {

        if (optionIds == null || optionIds.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(Map.of("deleted", 0, "skipped", 0, "requested", 0)));
        }
        log.info("[LIBRARY] Bulk deleting {} options", optionIds.size());

        List<Long> existing = optionRepository.findAllById(optionIds)
                .stream().map(o -> o.getId()).toList();
        int skipped = optionIds.size() - existing.size();

        if (!existing.isEmpty()) {
            // 2 bulk DELETE WHERE IN queries instead of N×3 individual queries.
            var rows = optionRepository.findAllById(existing);
            rows.forEach(o -> softDelete.mark(o, reason));
            optionRepository.saveAll(rows);
        }

        log.info("[LIBRARY] Bulk delete options complete | deleted={} | skipped={}", existing.size(), skipped);
        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "deleted", existing.size(), "skipped", skipped, "requested", optionIds.size())));
    }

    // ── Bulk delete sections ───────────────────────────────────────
    @DeleteMapping("/sections/bulk")
    @Transactional
    @Operation(summary = "Delete multiple library sections by ID list")
    public ResponseEntity<ApiResponse<Map<String, Object>>> bulkDeleteSections(
            @RequestBody List<Long> sectionIds,
            @RequestParam(required = false) String reason) {

        if (sectionIds == null || sectionIds.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(Map.of("deleted", 0, "skipped", 0, "requested", 0)));
        }
        log.info("[LIBRARY] Bulk deleting {} sections", sectionIds.size());

        List<Long> existing = sectionRepository.findAllById(sectionIds)
                .stream().map(s -> s.getId()).toList();
        int skipped = sectionIds.size() - existing.size();

        if (!existing.isEmpty()) {
            // 3 bulk DELETE WHERE IN queries instead of N×4 individual queries.
            var rows = sectionRepository.findAllById(existing);
            rows.forEach(x -> softDelete.mark(x, reason));
            sectionRepository.saveAll(rows);
        }

        log.info("[LIBRARY] Bulk delete sections complete | deleted={} | skipped={}", existing.size(), skipped);
        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "deleted", existing.size(), "skipped", skipped, "requested", sectionIds.size())));
    }

    // ── Library CSV import (questions only) ───────────────────────
    @PostMapping("/questions/import")
    @Operation(summary = "Import questions and options from a flat CSV — server-side OpenCSV")
    public ResponseEntity<ApiResponse<CsvImportResult>> importLibraryQuestions(
            @RequestParam("file") MultipartFile file) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[LIBRARY] CSV import | tenantId={} | file={} | size={}",
                tenantId, file.getOriginalFilename(), file.getSize());

        CsvImportResult result = csvImportService.importLibraryQuestions(file, tenantId);
        log.info("[LIBRARY] CSV import complete | success={} | failed={} | fatal={}",
                result.getSuccessCount(), result.getFailureCount(), result.isFatalError());

        HttpStatus status = result.isFatalError() ? HttpStatus.BAD_REQUEST
                : (result.hasErrors() ? HttpStatus.MULTI_STATUS : HttpStatus.CREATED);
        return ResponseEntity.status(status).body(ApiResponse.success(result));
    }

    // ═══════════════════════════════════════════════════════════
    // SECTIONS (standalone library sections)
    // ═══════════════════════════════════════════════════════════

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/sections")
    @Operation(summary = "Create a standalone reusable section")
    public ResponseEntity<ApiResponse<SectionResponse>> createSection(
            @Valid @RequestBody SectionCreateRequest req) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[LIBRARY] Creating section | tenantId={} | name=\"{}\"", tenantId, req.getName());

        AssessmentSection section = AssessmentSection.builder()
                .tenantId(tenantId).name(req.getName()).build();
        sectionRepository.save(section);
        log.info("[LIBRARY] Section created | id={}", section.getId());

        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(
                SectionResponse.builder().sectionId(section.getId()).name(section.getName()).build()));
    }

    @PutMapping("/sections/{sectionId}")
    @Operation(summary = "Rename a library section")
    public ResponseEntity<ApiResponse<SectionResponse>> updateSection(
            @PathVariable Long sectionId, @RequestBody SectionCreateRequest req) {

        // An empty body was a silent 200 no-op (test report F-11).
        if (req.getName() == null || req.getName().isBlank())
            throw new com.kashi.grc.common.exception.BusinessException("FIELD_REQUIRED",
                    "'name' is required.", HttpStatus.UNPROCESSABLE_ENTITY);
        log.info("[LIBRARY] Updating section | id={}", sectionId);
        AssessmentSection section = sectionRepository.findById(sectionId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentSection", sectionId));

        if (req.getName() != null && !req.getName().isBlank()) section.setName(req.getName());
        sectionRepository.save(section);
        log.info("[LIBRARY] Section updated | id={}", sectionId);

        return ResponseEntity.ok(ApiResponse.success(
                SectionResponse.builder().sectionId(section.getId()).name(section.getName()).build()));
    }

    @DeleteMapping("/sections/{sectionId}")
    @Transactional
    @Operation(summary = "Delete a library section — removes all template and question mappings")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteSection(
            @PathVariable Long sectionId,
            @RequestParam(required = false) String reason) {

        log.info("[LIBRARY] Deleting section | id={}", sectionId);
        sectionRepository.findById(sectionId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentSection", sectionId));

        long qMappings = sectionQuestionMappingRepository.countBySectionId(sectionId);
        long tMappings = templateSectionMappingRepository.findBySectionId(sectionId).size();
        log.info("[LIBRARY] Retiring section id={} | {} question-mappings and {} template-mappings kept",
                sectionId, qMappings, tMappings);

        var section = sectionRepository.findById(sectionId).orElseThrow();
        softDelete.mark(section, reason);
        sectionRepository.save(section);
        log.info("[LIBRARY] Section retired | id={} | reason=\"{}\"", sectionId, reason);

        return ResponseEntity.ok(ApiResponse.success(Map.of("deleted", true, "sectionId", sectionId)));
    }

    @GetMapping("/sections")
    @Operation(summary = "List library sections — paginated")
    public ResponseEntity<ApiResponse<PaginatedResponse<SectionResponse>>> listSections(
            @RequestParam Map<String, String> allParams) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();

        return ResponseEntity.ok(ApiResponse.success(dbRepository.findAll(
                AssessmentSection.class, utilityService.getpageDetails(allParams),
                (cb, root) -> {
                    List<Predicate> preds = new ArrayList<>();
                    if (!isSystem) preds.add(cb.or(
                            cb.isNull(root.get("tenantId")),
                            cb.equal(root.get("tenantId"), tenantId)));
                    return preds;
                },
                (cb, root) -> Map.of("name", root.get("name")),
                s -> SectionResponse.builder().sectionId(s.getId()).name(s.getName()).build())));
    }

    // ═══════════════════════════════════════════════════════════
    // PRIVATE HELPERS
    // ═══════════════════════════════════════════════════════════

    private int linkOptionsToQuestion(Long questionId, List<Long> optionIds) {
        if (optionIds == null || optionIds.isEmpty()) return 0;
        int count = 0;
        for (int i = 0; i < optionIds.size(); i++) {
            Long optId = optionIds.get(i);
            if (!optionRepository.existsById(optId)) {
                log.warn("[LIBRARY] Option id={} not found — skipping link", optId);
                continue;
            }
            if (questionOptionMappingRepository.existsByQuestionIdAndOptionId(questionId, optId)) {
                log.debug("[LIBRARY] Option id={} already linked to question id={}", optId, questionId);
                continue;
            }
            try {
                questionOptionMappingRepository.save(QuestionOptionMapping.builder()
                        .questionId(questionId).optionId(optId).orderNo(i + 1).build());
                count++;
            } catch (DataIntegrityViolationException e) {
                // Concurrent import created the same mapping between our existsBy check and save.
                // The DB unique constraint on (question_id, option_id) caught it — treat as already linked.
                log.debug("[LIBRARY] Option id={} → question id={} race-condition duplicate — skipping", optId, questionId);
            }
        }
        return count;
    }

    private OptionResponse toOptionResponse(AssessmentQuestionOption o) {
        return OptionResponse.builder()
                .optionId(o.getId()).optionValue(o.getOptionValue()).score(o.getScore()).build();
    }

    private LibraryQuestionResponse toLibraryQuestionResponse(AssessmentQuestion q, int linked) {
        return LibraryQuestionResponse.builder()
                .questionId(q.getId()).questionText(q.getQuestionText())
                .responseType(q.getResponseType())
                .questionTag(q.getQuestionTag())   // null = untagged, guard system skips
                .requiresEvidence(q.isRequiresEvidence())
                .optionsLinked(linked).build();
    }
}