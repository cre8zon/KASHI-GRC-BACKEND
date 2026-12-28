package com.kashi.grc.assessment.controller;

import com.kashi.grc.assessment.domain.*;
import com.kashi.grc.assessment.dto.request.*;
import com.kashi.grc.assessment.dto.response.*;
import com.kashi.grc.assessment.repository.*;
import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.dto.CsvImportResult;
import com.kashi.grc.common.dto.PaginatedResponse;
import com.kashi.grc.common.exception.BusinessException;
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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Template management: create/edit/delete templates, map sections into templates,
 * map questions into sections, publish/unpublish, and bulk CSV import.
 *
 * All relationships are managed via join tables:
 *   template ↔ section  via TemplateSectionMapping  (order_no here)
 *   section  ↔ question via SectionQuestionMapping   (weight, is_mandatory, order_no here)
 *
 * Platform Admin rules:
 *   - Can create, edit, delete, publish, UNPUBLISH any template (including PUBLISHED)
 *   - tenantId=null means global template visible to all orgs
 *
 * Org user rules:
 *   - Can read PUBLISHED templates only
 *   - Cannot modify templates they don't own
 */
@Slf4j
@RestController
@Tag(name = "Assessment Templates", description = "Template creation, mapping, publish, and CSV import")
@RequiredArgsConstructor
public class AssessmentTemplateController {

    private final AssessmentTemplateRepository      templateRepository;
    private final AssessmentSectionRepository       sectionRepository;
    private final AssessmentQuestionRepository      questionRepository;
    private final AssessmentQuestionOptionRepository optionRepository;
    private final TemplateSectionMappingRepository  templateSectionMappingRepository;
    private final SectionQuestionMappingRepository  sectionQuestionMappingRepository;
    private final QuestionOptionMappingRepository   questionOptionMappingRepository;
    private final DbRepository                      dbRepository;
    private final com.kashi.grc.assessment.service.AssessmentTemplateStructureCacheService templateStructureCacheService;
    private final UtilityService                    utilityService;
    private final CsvImportService                  csvImportService;
    private final com.kashi.grc.common.service.SoftDeleteService softDelete;
    private final AssessmentTemplateInstanceRepository templateInstanceRepository;
    private final com.kashi.grc.common.security.PermissionGate permissionGate;

    // ═══════════════════════════════════════════════════════════
    // TEMPLATE CRUD
    // ═══════════════════════════════════════════════════════════

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/v1/assessment-templates")
    @Operation(summary = "Create a DRAFT assessment template")
    public ResponseEntity<ApiResponse<TemplateResponse>> createTemplate(
            @Valid @RequestBody TemplateCreateRequest req) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[TEMPLATE] Creating template | tenantId={} | name=\"{}\"", tenantId, req.getName());

        AssessmentTemplate t = AssessmentTemplate.builder()
                .tenantId(tenantId).name(req.getName())
                .version(req.getVersion() != null ? req.getVersion() : 1)
                .status("DRAFT").build();
        templateRepository.save(t);
        log.info("[TEMPLATE] Template created | id={} | name=\"{}\"", t.getId(), t.getName());

        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(toTemplateResponse(t)));
    }

    @PutMapping("/v1/assessment-templates/{templateId}")
    @Operation(summary = "Update template name/version — DRAFT only (Platform Admin can also update PUBLISHED)")
    public ResponseEntity<ApiResponse<TemplateResponse>> updateTemplate(
            @PathVariable Long templateId, @Valid @RequestBody TemplateCreateRequest req) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[TEMPLATE] Updating template | id={} | isSystem={}", templateId, isSystem);

        AssessmentTemplate t = findTemplate(templateId, isSystem, tenantId);
        if ("PUBLISHED".equals(t.getStatus()) && !isSystem) {
            throw new BusinessException("TEMPLATE_PUBLISHED",
                    "Only Platform Admin can edit a published template. Unpublish it first.");
        }

        if (req.getName() != null && !req.getName().isBlank()) t.setName(req.getName());
        if (req.getVersion() != null) t.setVersion(req.getVersion());
        templateRepository.save(t);
        log.info("[TEMPLATE] Template updated | id={} | name=\"{}\"", t.getId(), t.getName());

        return ResponseEntity.ok(ApiResponse.success(toTemplateResponse(t)));
    }

    @DeleteMapping("/v1/assessment-templates/{templateId}")
    @Transactional
    @Operation(summary = "Delete a template — Platform Admin can delete even PUBLISHED templates")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteTemplate(
            @PathVariable Long templateId,
            @RequestParam(required = false) String reason) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[TEMPLATE] Deleting template | id={} | isSystem={}", templateId, isSystem);

        AssessmentTemplate t = findTemplate(templateId, isSystem, tenantId);
        if ("PUBLISHED".equals(t.getStatus()) && !isSystem) {
            throw new BusinessException("TEMPLATE_PUBLISHED",
                    "Only Platform Admin can delete a published template. Unpublish it first.");
        }

        // -- REFUSE IF IT HAS BEEN INSTANTIATED ------------------------------
        //
        // An assessment_template_instances row is a snapshot taken when a real
        // vendor assessment started from this template. Those live assessments
        // read their questions through the snapshot, so retiring the template
        // does not break them — but deleting the template out from under a
        // running assessment is a different thing from retiring one nobody has
        // used, and the person clicking Delete should be told which they are
        // doing rather than finding out afterwards.
        //
        // Blocked rather than cascaded, exactly as the audit template delete
        // blocks on started project plans.
        long instantiated = templateInstanceRepository.countByOriginalTemplateId(templateId);
        softDelete.refuseIfInUse(instantiated, "assessments have already started from this template");

        // Mappings stay. They are the record of what this template contained,
        // and a retired template that can still show its sections is what
        // anyone reviewing an old assessment needs.
        long sectionMappings = templateSectionMappingRepository.countByTemplateId(templateId);

        softDelete.mark(t, reason);
        templateRepository.save(t);
        log.info("[TEMPLATE] Template retired | id={} | {} section mappings kept | reason=\"{}\"",
                templateId, sectionMappings, reason);

        return ResponseEntity.ok(ApiResponse.success(Map.of("deleted", true, "templateId", templateId)));
    }

    @PutMapping("/v1/assessment-templates/{templateId}/publish")
    @Transactional
    @Operation(summary = "Publish a DRAFT template — makes it available for vendor assessments")
    public ResponseEntity<ApiResponse<TemplateResponse>> publishTemplate(
            @PathVariable Long templateId) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[TEMPLATE] Publishing template | id={}", templateId);

        AssessmentTemplate t = findTemplate(templateId, isSystem, tenantId);
        if ("PUBLISHED".equals(t.getStatus())) {
            throw new BusinessException("ALREADY_PUBLISHED", "Template is already published");
        }

        long sectionCount  = templateSectionMappingRepository.countByTemplateId(templateId);
        // FIX: single subquery instead of N countBySectionId calls (one per section)
        long questionCount = sectionQuestionMappingRepository.countQuestionsForTemplate(templateId);

        if (sectionCount == 0) {
            throw new BusinessException("TEMPLATE_EMPTY", "Cannot publish a template with no sections");
        }
        if (questionCount == 0) {
            throw new BusinessException("TEMPLATE_NO_QUESTIONS",
                    "Cannot publish a template with no questions in any section");
        }

        t.setStatus("PUBLISHED");
        t.setPublishedAt(LocalDateTime.now());
        t.setUnpublishedAt(null);
        templateRepository.save(t);
        log.info("[TEMPLATE] Template published | id={} | sections={} | questions={}",
                templateId, sectionCount, questionCount);

        return ResponseEntity.ok(ApiResponse.success(toTemplateResponse(t)));
    }

    @PutMapping("/v1/assessment-templates/{templateId}/unpublish")
    @Transactional
    @Operation(summary = "Unpublish a template — Platform Admin only, reverts to DRAFT for editing")
    public ResponseEntity<ApiResponse<TemplateResponse>> unpublishTemplate(
            @PathVariable Long templateId) {

        boolean isSystem = utilityService.isSystemUser();
        if (!isSystem) {
            throw new BusinessException("FORBIDDEN",
                    "Only Platform Admin can unpublish templates",
                    HttpStatus.FORBIDDEN);
        }
        log.info("[TEMPLATE] Unpublishing template | id={}", templateId);

        AssessmentTemplate t = templateRepository.findById(templateId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentTemplate", templateId));
        if ("DRAFT".equals(t.getStatus())) {
            throw new BusinessException("ALREADY_DRAFT", "Template is already in DRAFT status");
        }

        t.setStatus("DRAFT");
        t.setUnpublishedAt(LocalDateTime.now());
        templateRepository.save(t);
        log.info("[TEMPLATE] Template unpublished | id={} — now DRAFT, editable again", templateId);

        return ResponseEntity.ok(ApiResponse.success(toTemplateResponse(t)));
    }

    // ═══════════════════════════════════════════════════════════
    // LIST + GET
    // ═══════════════════════════════════════════════════════════

    @GetMapping("/v1/assessment-templates")
    @Operation(summary = "List templates — Platform Admin sees all, orgs see only PUBLISHED")
    public ResponseEntity<ApiResponse<PaginatedResponse<TemplateResponse>>> listTemplates(
            @RequestParam Map<String, String> allParams) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.debug("[TEMPLATE] Listing templates | isSystem={} | tenantId={}", isSystem, tenantId);

        return ResponseEntity.ok(ApiResponse.success(dbRepository.findAll(
                AssessmentTemplate.class, utilityService.getpageDetails(allParams),
                (cb, root) -> {
                    List<Predicate> preds = new ArrayList<>();
                    if (!isSystem) {
                        // Org users see global (null tenantId) + own, PUBLISHED only
                        preds.add(cb.or(
                                cb.isNull(root.get("tenantId")),
                                cb.equal(root.get("tenantId"), tenantId)));
                        String statusParam = allParams.get("status");
                        preds.add(cb.equal(root.get("status"),
                                statusParam != null ? statusParam : "PUBLISHED"));
                    }
                    return preds;
                },
                (cb, root) -> Map.of("name", root.get("name"), "status", root.get("status")),
                this::toTemplateResponse)));
    }

    @GetMapping("/v1/assessment-templates/{templateId}/full")
    @Operation(summary = "Get full template structure with sections, questions, and options")
    public ResponseEntity<ApiResponse<TemplateResponse>> getFull(@PathVariable Long templateId) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.debug("[TEMPLATE] Getting full template | id={}", templateId);

        AssessmentTemplate t = findTemplate(templateId, isSystem, tenantId);

        // ── Query 1: All section mappings for this template ──────────────────
        List<TemplateSectionMapping> sectionMappings =
                templateSectionMappingRepository.findByTemplateIdOrderByOrderNo(templateId);

        if (sectionMappings.isEmpty()) {
            TemplateResponse empty = TemplateResponse.builder()
                    .templateId(t.getId()).name(t.getName()).version(t.getVersion())
                    .status(t.getStatus()).publishedAt(t.getPublishedAt())
                    .createdAt(t.getCreatedAt()).sections(List.of()).build();
            return ResponseEntity.ok(ApiResponse.success(empty));
        }

        Set<Long> sectionIds = sectionMappings.stream()
                .map(TemplateSectionMapping::getSectionId)
                .collect(Collectors.toSet());

        // ── Query 2: All sections by ID in one IN clause ─────────────────────
        Map<Long, AssessmentSection> sectionMap = sectionRepository.findAllByIdIn(sectionIds)
                .stream().collect(Collectors.toMap(AssessmentSection::getId, s -> s));

        // ── Query 3: All question mappings for all sections at once ──────────
        List<SectionQuestionMapping> allQuestionMappings =
                sectionQuestionMappingRepository.findBySectionIdInOrderByOrderNo(sectionIds);

        Set<Long> questionIds = allQuestionMappings.stream()
                .map(SectionQuestionMapping::getQuestionId)
                .collect(Collectors.toSet());

        Map<Long, AssessmentQuestion> questionMap = questionRepository.findAllByIdIn(questionIds)
                .stream().collect(Collectors.toMap(AssessmentQuestion::getId, q -> q));

        // ── Query 4: All option mappings for all questions at once ───────────
        List<QuestionOptionMapping> allOptionMappings = questionIds.isEmpty()
                ? List.of()
                : questionOptionMappingRepository.findByQuestionIdInOrderByOrderNo(questionIds);

        Set<Long> optionIds = allOptionMappings.stream()
                .map(QuestionOptionMapping::getOptionId)
                .collect(Collectors.toSet());

        Map<Long, AssessmentQuestionOption> optionMap = optionRepository.findAllByIdIn(optionIds)
                .stream().collect(Collectors.toMap(AssessmentQuestionOption::getId, o -> o));

        // ── Group question mappings by sectionId ─────────────────────────────
        Map<Long, List<SectionQuestionMapping>> qMappingsBySectionId = allQuestionMappings.stream()
                .collect(Collectors.groupingBy(SectionQuestionMapping::getSectionId));

        // ── Group option mappings by questionId ──────────────────────────────
        Map<Long, List<QuestionOptionMapping>> oMappingsByQuestionId = allOptionMappings.stream()
                .collect(Collectors.groupingBy(QuestionOptionMapping::getQuestionId));

        // ── Assemble response (pure Java, zero additional DB hits) ───────────
        List<SectionResponse> sections = sectionMappings.stream()
                .map(tsm -> {
                    AssessmentSection section = sectionMap.get(tsm.getSectionId());
                    if (section == null) return null;

                    List<QuestionResponse> questions = qMappingsBySectionId
                            .getOrDefault(tsm.getSectionId(), List.of()).stream()
                            .map(sqm -> {
                                AssessmentQuestion q = questionMap.get(sqm.getQuestionId());
                                if (q == null) return null;

                                List<OptionResponse> options = oMappingsByQuestionId
                                        .getOrDefault(sqm.getQuestionId(), List.of()).stream()
                                        .map(qom -> {
                                            AssessmentQuestionOption o = optionMap.get(qom.getOptionId());
                                            return o == null ? null : OptionResponse.builder()
                                                                      .optionId(o.getId())
                                                                      .optionValue(o.getOptionValue())
                                                                      .score(o.getScore()).build();
                                        })
                                        .filter(Objects::nonNull).toList();

                                return QuestionResponse.builder()
                                        .questionId(q.getId())
                                        .questionText(q.getQuestionText())
                                        .responseType(q.getResponseType())
                                        .questionTag(q.getQuestionTag())
                                        .weight(sqm.getWeight())
                                        .isMandatory(sqm.isMandatory())
                                        .orderNo(sqm.getOrderNo())
                                        .options(options).build();
                            })
                            .filter(Objects::nonNull).toList();

                    return SectionResponse.builder()
                            .sectionId(section.getId())
                            .name(section.getName())
                            .orderNo(tsm.getOrderNo())
                            .questions(questions).build();
                })
                .filter(Objects::nonNull).toList();

        TemplateResponse response = TemplateResponse.builder()
                .templateId(t.getId()).name(t.getName()).version(t.getVersion())
                .status(t.getStatus()).publishedAt(t.getPublishedAt())
                .createdAt(t.getCreatedAt()).sections(sections).build();

        return ResponseEntity.ok(ApiResponse.success(response));
    }

    // ═══════════════════════════════════════════════════════════
    // SECTION MAPPING INTO TEMPLATE
    // ═══════════════════════════════════════════════════════════

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/v1/assessment-templates/{templateId}/sections/{sectionId}")
    @Operation(summary = "Map an existing library section into a template")
    public ResponseEntity<ApiResponse<Map<String, Object>>> mapSectionToTemplate(
            @PathVariable Long templateId,
            @PathVariable Long sectionId,
            @RequestParam(defaultValue = "0") int orderNo) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[TEMPLATE] Mapping section id={} into template id={} | orderNo={}",
                sectionId, templateId, orderNo);

        AssessmentTemplate t = findTemplate(templateId, isSystem, tenantId);
        guardDraft(t, isSystem);

        sectionRepository.findById(sectionId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentSection", sectionId));

        if (templateSectionMappingRepository.existsByTemplateIdAndSectionId(templateId, sectionId)) {
            throw new BusinessException("ALREADY_MAPPED",
                    "Section " + sectionId + " is already mapped to this template");
        }

        // Auto-assign order if not provided
        int effectiveOrder = orderNo > 0 ? orderNo
                : (int) templateSectionMappingRepository.countByTemplateId(templateId) + 1;

        templateSectionMappingRepository.save(TemplateSectionMapping.builder()
                .templateId(templateId).sectionId(sectionId).orderNo(effectiveOrder).build());
        templateStructureCacheService.evictTemplateStructure(templateId);

        log.info("[TEMPLATE] Section id={} mapped to template id={} at order={}", sectionId, templateId, effectiveOrder);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(
                Map.of("templateId", templateId, "sectionId", sectionId, "orderNo", effectiveOrder)));
    }

    @DeleteMapping("/v1/assessment-templates/{templateId}/sections/{sectionId}")
    @Transactional
    @Operation(summary = "Remove a section from a template (section stays in library)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> unmapSectionFromTemplate(
            @PathVariable Long templateId, @PathVariable Long sectionId) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[TEMPLATE] Unmapping section id={} from template id={}", sectionId, templateId);

        AssessmentTemplate t = findTemplate(templateId, isSystem, tenantId);
        guardDraft(t, isSystem);

        templateSectionMappingRepository.deleteByTemplateIdAndSectionId(templateId, sectionId);
        templateStructureCacheService.evictTemplateStructure(templateId);
        log.info("[TEMPLATE] Section id={} unmapped from template id={}", sectionId, templateId);

        return ResponseEntity.ok(ApiResponse.success(
                Map.of("templateId", templateId, "sectionId", sectionId, "unmapped", true)));
    }

    // ═══════════════════════════════════════════════════════════
    // QUESTION MAPPING INTO SECTION (within a template context)
    // ═══════════════════════════════════════════════════════════

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/v1/assessment-sections/{sectionId}/questions/{questionId}")
    @Operation(summary = "Map a library question into a section with weight/mandatory/order")
    public ResponseEntity<ApiResponse<Map<String, Object>>> mapQuestionToSection(
            @PathVariable Long sectionId,
            @PathVariable Long questionId,
            @RequestBody SectionQuestionRequest req) {

        log.info("[TEMPLATE] Mapping question id={} into section id={} | weight={} | mandatory={}",
                questionId, sectionId, req.getWeight(), req.getIsMandatory());

        requireSectionEditable(sectionId);
        questionRepository.findById(questionId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentQuestion", questionId));

        if (sectionQuestionMappingRepository.existsBySectionIdAndQuestionId(sectionId, questionId)) {
            throw new BusinessException("ALREADY_MAPPED",
                    "Question " + questionId + " is already mapped to section " + sectionId);
        }

        int effectiveOrder = req.getOrderNo() != null && req.getOrderNo() > 0
                ? req.getOrderNo()
                : (int) sectionQuestionMappingRepository.countBySectionId(sectionId) + 1;

        sectionQuestionMappingRepository.save(SectionQuestionMapping.builder()
                .sectionId(sectionId).questionId(questionId)
                .orderNo(effectiveOrder)
                .weight(req.getWeight())
                .isMandatory(Boolean.TRUE.equals(req.getIsMandatory()))
                .build());
        evictTemplatesContainingSection(sectionId);

        log.info("[TEMPLATE] Question id={} mapped to section id={} at order={}", questionId, sectionId, effectiveOrder);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(Map.of(
                "sectionId", sectionId, "questionId", questionId,
                "orderNo", effectiveOrder,
                "weight", req.getWeight() != null ? req.getWeight() : 0,
                "isMandatory", Boolean.TRUE.equals(req.getIsMandatory()))));
    }

    @PutMapping("/v1/assessment-sections/{sectionId}/questions/{questionId}")
    @Operation(summary = "Update weight/mandatory/order for a question-section mapping")
    public ResponseEntity<ApiResponse<Map<String, Object>>> updateQuestionMapping(
            @PathVariable Long sectionId,
            @PathVariable Long questionId,
            @RequestBody SectionQuestionRequest req) {

        log.info("[TEMPLATE] Updating question mapping | sectionId={} | questionId={}", sectionId, questionId);
        requireSectionEditable(sectionId);

        SectionQuestionMapping sqm = sectionQuestionMappingRepository
                .findBySectionIdAndQuestionId(sectionId, questionId)
                .orElseThrow(() -> new BusinessException("MAPPING_NOT_FOUND",
                        "Question " + questionId + " is not mapped to section " + sectionId));

        if (req.getWeight() != null)      sqm.setWeight(req.getWeight());
        if (req.getIsMandatory() != null) sqm.setMandatory(Boolean.TRUE.equals(req.getIsMandatory()));
        if (req.getOrderNo() != null)     sqm.setOrderNo(req.getOrderNo());
        sectionQuestionMappingRepository.save(sqm);
        evictTemplatesContainingSection(sectionId);

        log.info("[TEMPLATE] Question mapping updated | sectionId={} | questionId={}", sectionId, questionId);
        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "sectionId", sectionId, "questionId", questionId,
                "weight", sqm.getWeight() != null ? sqm.getWeight() : 0,
                "isMandatory", sqm.isMandatory(), "orderNo", sqm.getOrderNo())));
    }

    @DeleteMapping("/v1/assessment-sections/{sectionId}/questions/{questionId}")
    @Transactional
    @Operation(summary = "Remove a question from a section (question stays in library)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> unmapQuestionFromSection(
            @PathVariable Long sectionId, @PathVariable Long questionId) {

        log.info("[TEMPLATE] Unmapping question id={} from section id={}", questionId, sectionId);
        requireSectionEditable(sectionId);
        sectionQuestionMappingRepository.deleteBySectionIdAndQuestionId(sectionId, questionId);
        evictTemplatesContainingSection(sectionId);
        log.info("[TEMPLATE] Question id={} unmapped from section id={}", questionId, sectionId);

        return ResponseEntity.ok(ApiResponse.success(
                Map.of("sectionId", sectionId, "questionId", questionId, "unmapped", true)));
    }

    // ═══════════════════════════════════════════════════════════
    // CSV BULK IMPORT (backend OpenCSV)
    // ═══════════════════════════════════════════════════════════

    @PostMapping("/v1/assessment-templates/import")
    @Operation(summary = "Import a full template from CSV — parsed server-side using OpenCSV")
    public ResponseEntity<ApiResponse<CsvImportResult>> importTemplate(
            @RequestParam("file") MultipartFile file) {

        boolean isSystem = utilityService.isSystemUser();
        Long tenantId    = isSystem ? null : utilityService.getLoggedInDataContext().getTenantId();
        log.info("[TEMPLATE] CSV import requested | tenantId={} | file={} | size={}",
                tenantId, file.getOriginalFilename(), file.getSize());

        CsvImportResult result = csvImportService.importAssessmentTemplate(file, tenantId);

        log.info("[TEMPLATE] CSV import complete | templateId={} | success={} | failed={} | fatal={}",
                result.getCreatedEntityId(), result.getSuccessCount(),
                result.getFailureCount(), result.isFatalError());

        HttpStatus status = result.isFatalError()
                ? HttpStatus.BAD_REQUEST
                : (result.hasErrors() ? HttpStatus.MULTI_STATUS : HttpStatus.CREATED);

        return ResponseEntity.status(status).body(ApiResponse.success(result));
    }

    // ═══════════════════════════════════════════════════════════
    // PRIVATE HELPERS
    // ═══════════════════════════════════════════════════════════

    /**
     * Who may change which questions a section holds (test report F-03).
     *
     * These three endpoints had no check at all: vendor, auditee and auditor
     * users could add questions to any section, including another
     * organisation's and the platform library's.
     *
     *   - Platform operators: any section.
     *   - Everyone else: must hold ASSESSMENT_CREATE (the permission the
     *     Assessment Templates page is gated on) on the organisation side,
     *     and the section must belong to their own organisation. A platform
     *     library section (tenant_id NULL) is shared by every organisation,
     *     so editing it from one org would change it for all of them.
     *
     * The side check is on Role.side, which is structural — not a role name.
     */
    private void requireSectionEditable(Long sectionId) {
        AssessmentSection section = sectionRepository.findById(sectionId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentSection", sectionId));
        if (permissionGate.isPlatform()) return;

        permissionGate.require("ASSESSMENT_CREATE");
        if (!permissionGate.has("SIDE_ORGANIZATION")) {
            throw new BusinessException("PERMISSION_DENIED",
                    "You do not have permission to perform this action.", HttpStatus.FORBIDDEN);
        }
        Long callerTenant = utilityService.getLoggedInDataContext().getTenantId();
        if (section.getTenantId() == null || !section.getTenantId().equals(callerTenant)) {
            throw new BusinessException("SECTION_NOT_EDITABLE",
                    "This section belongs to the platform library or another organisation "
                            + "and cannot be changed here.", HttpStatus.FORBIDDEN);
        }
    }

    private AssessmentTemplate findTemplate(Long templateId, boolean isSystem, Long callerTenantId) {
        return templateRepository.findById(templateId)
                .filter(t -> isSystem
                        || t.getTenantId() == null
                        || t.getTenantId().equals(callerTenantId))
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentTemplate", templateId));
    }

    /**
     * Org users cannot modify published templates.
     * Platform Admin can modify published templates directly (they can also unpublish first).
     */
    private void guardDraft(AssessmentTemplate t, boolean isSystem) {
        if ("PUBLISHED".equals(t.getStatus()) && !isSystem) {
            throw new BusinessException("TEMPLATE_PUBLISHED",
                    "Cannot modify a published template. Only Platform Admin can edit published templates.");
        }
    }

    /**
     * A library section can be mapped into more than one template — question
     * edits at the section level (add/update/remove) affect every template
     * that includes this section, so every one of their cached structures
     * needs evicting, not just "the" template (there isn't a single one to
     * assume). Platform Admin CAN edit a PUBLISHED template's questions
     * directly (see guardDraft — the published-lock only applies to non-system
     * users), so relying on the 30-min TTL alone here would be wrong, not just
     * slow: a published, already-in-use template could silently keep serving
     * stale structure to new instantiations for up to 30 minutes after an
     * admin edit.
     */
    private void evictTemplatesContainingSection(Long sectionId) {
        templateSectionMappingRepository.findBySectionId(sectionId)
                .forEach(tsm -> templateStructureCacheService.evictTemplateStructure(tsm.getTemplateId()));
    }

    private TemplateResponse toTemplateResponse(AssessmentTemplate t) {
        return TemplateResponse.builder()
                .templateId(t.getId()).name(t.getName()).version(t.getVersion())
                .status(t.getStatus()).publishedAt(t.getPublishedAt())
                .createdAt(t.getCreatedAt()).build();
    }
}