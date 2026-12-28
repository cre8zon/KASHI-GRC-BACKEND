package com.kashi.grc.assessment.controller;

import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.dto.PaginatedResponse;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.repository.DbRepository;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.guard.service.GuardEvaluator;
import com.kashi.grc.guard.event.ModuleSubmitEvent;
import com.kashi.grc.notification.service.NotificationService;
import com.kashi.grc.actionitem.repository.ActionItemRepository;
import com.kashi.grc.actionitem.domain.ActionItem;
import com.kashi.grc.actionitem.specification.ActionItemSpecification;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.assessment.domain.*;
import com.kashi.grc.assessment.dto.request.*;
import com.kashi.grc.assessment.dto.response.*;
import com.kashi.grc.assessment.repository.*;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.domain.VendorTemplateSelection;
import com.kashi.grc.vendor.repository.VendorRepository;
import com.kashi.grc.vendor.repository.RiskTemplateMappingRepository;
import com.kashi.grc.vendor.repository.VendorTemplateSelectionRepository;
import com.kashi.grc.workflow.domain.*;
import com.kashi.grc.workflow.dto.request.TaskActionRequest;
import com.kashi.grc.workflow.dto.response.TaskInstanceResponse;
import com.kashi.grc.workflow.dto.response.WorkflowInstanceResponse;
import com.kashi.grc.workflow.enums.ActionType;
import com.kashi.grc.workflow.enums.StepStatus;
import com.kashi.grc.assessment.service.AssessmentAssignmentService;
import com.kashi.grc.assessment.service.AssessmentObligationService;
import com.kashi.grc.workflow.enums.StepAction;
import com.kashi.grc.workflow.enums.TaskStatus;
import com.kashi.grc.workflow.enums.WorkflowStatus;
import com.kashi.grc.workflow.service.TaskSectionCompletionService;
import org.springframework.context.ApplicationEventPublisher;
import com.kashi.grc.workflow.repository.*;
import com.kashi.grc.assessment.repository.ContributorSectionSubmissionRepository;
import com.kashi.grc.assessment.domain.ContributorSectionSubmission;
import com.kashi.grc.workflow.service.WorkflowEngineService;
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

import java.time.LocalDateTime;
import java.util.*;

/**
 * AssessmentController — assessment responses, reviews, and workflow task actions.
 *
 * ══ STEP-GATED ACCESS CONTROL (new) ══════════════════════════════════════════
 *
 * assertUserHasActiveTask() is now called at the top of:
 *   - getAssessment()       — vendor view of the assessment form
 *   - submitAnswer()        — vendor submitting a response to a question
 *   - reviewAssessment()    — org reviewer loading the submitted assessment
 *
 * This ensures that only users who have been explicitly assigned a PENDING task
 * for the current workflow step can access the assessment data. Any authenticated
 * vendor user who knows an assessmentId but has no active task will receive 403.
 *
 * The guard works by:
 *   1. Loading the VendorAssessment → VendorAssessmentCycle → WorkflowInstance.
 *   2. Looking up all PENDING TaskInstances for the current user.
 *   3. Checking if any of those tasks belong to the active workflow instance.
 *   4. If none found → 403 ACCESS_DENIED.
 *
 * If no workflow instance is linked to the cycle (e.g. org-only assessments without
 * a workflow), the guard passes without restriction.
 *
 * ══ GETMYTASKS ENDPOINT — uses WorkflowEngineService enriched mapper ══════════
 *
 * getMyTasks() now delegates task fetching to workflowEngineService.getPendingTasksForUser()
 * and workflowEngineService.getAllTasksForUser() which return the enriched
 * TaskInstanceResponse with stepName, entityType, entityId, priority, and workflowName.
 *
 * This is the single source of truth for task enrichment — the frontend TaskInbox
 * and resolveTaskRoute() receive all the data they need from this endpoint.
 *
 * ══ ALL OTHER METHODS ARE UNCHANGED ══════════════════════════════════════════
 *   executeAssessment, getVendorAssessments, submitAnswer (guard added only),
 *   addComment, submitAssessment, reviewAssessment (guard added only),
 *   listAssessments, actOnTask, getInstanceStatus, assignSection,
 *   assignQuestion, getMySections, getMyQuestions, buildSectionInstances.
 */
@Slf4j
@RestController
@Tag(name = "Assessment & Workflow Actions", description = "Assessment responses, reviews, and workflow actions")
@RequiredArgsConstructor
public class AssessmentController {

    private final VendorAssessmentRepository           assessmentRepository;
    /** Who may evaluate which question, and who may delegate — see assertCanEvaluate. */
    private final com.kashi.grc.assessment.service.AssessmentAccessGuard accessGuard;
    private final VendorAssessmentCycleRepository      cycleRepository;
    private final AssessmentTemplateInstanceRepository templateInstanceRepository;
    private final AssessmentSectionInstanceRepository  sectionInstanceRepository;
    private final AssessmentQuestionInstanceRepository questionInstanceRepository;
    private final AssessmentOptionInstanceRepository   optionInstanceRepository;
    private final AssessmentResponseRepository         responseRepository;
    private final QuestionCommentRepository            commentRepository;
    private final AssessmentTemplateRepository         templateRepository;
    private final AssessmentSectionRepository          sectionRepository;
    private final AssessmentQuestionRepository         questionRepository;
    private final AssessmentQuestionOptionRepository   optionRepository;
    private final TemplateSectionMappingRepository     templateSectionMappingRepository;
    private final SectionQuestionMappingRepository     sectionQuestionMappingRepository;
    private final QuestionOptionMappingRepository      questionOptionMappingRepository;
    private final VendorRepository                     vendorRepository;
    private final RiskTemplateMappingRepository        mappingRepository;
    private final VendorTemplateSelectionRepository    templateSelectionRepository;
    private final WorkflowInstanceRepository           workflowInstanceRepository;
    private final WorkflowStepRepository               stepRepository;
    private final StepInstanceRepository               stepInstanceRepository;
    private final TaskInstanceRepository               taskInstanceRepository;
    private final WorkflowEngineService                workflowEngineService;
    // Issue 3 — resolves and enforces what a workflow step declares about its
    // assignee (WorkflowStep.assignableSide / assignableRoleId).
    private final AssessmentAssignmentService          assignmentService;
    private final TaskSectionCompletionService         sectionCompletionService;   // Gap 3
    private final ApplicationEventPublisher            eventPublisher;             // Gap 3
    private final DbRepository                         dbRepository;
    private final com.kashi.grc.usermanagement.repository.UserRepository userRepository;
    private final TaskSectionItemRepository taskSectionItemRepository;
    private final ContributorSectionSubmissionRepository contributorSectionSubmissionRepository;
    // Closes a person's open per-question assignment obligations for one
    // section. Shared with ReviewController's assistant path, which had the
    // same loop and the same early-return bug above it.
    private final AssessmentObligationService          obligationService;
    private final UtilityService                       utilityService;
    private final com.kashi.grc.common.security.PermissionGate permissionGate;
    private final GuardEvaluator                        guardEvaluator;
    private final ActionItemRepository                   actionItemRepository;
    private final NotificationService                    notificationService;
    private final com.kashi.grc.document.repository.DocumentLinkRepository documentLinkRepository;
    private final com.kashi.grc.comment.repository.EntityCommentRepository entityCommentRepository;
    private final com.kashi.grc.assessment.service.AssessmentScoreSyncService scoreSyncService;
    // A tier's "requires SOC 2 / ISO 27001" is checked before the CISO's final approval.
    private final com.kashi.grc.vendor.service.VendorCertificateService certificateService;
    private final AssessmentReportRepository reportRepository;

    // ── 9.1 Execute Assessment (logic unchanged) ───────────────────────────────

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/v1/workflows/tasks/{taskId}/execute-assessment")
    @Transactional
    @Operation(summary = "System: snapshot template into instances, create assessment, advance workflow")
    public ResponseEntity<ApiResponse<Map<String, Object>>> executeAssessment(
            @PathVariable Long taskId) {

        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        Long userId   = utilityService.getLoggedInDataContext().getId();

        TaskInstance task = taskInstanceRepository.findById(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("TaskInstance", taskId));
        StepInstance stepInst = stepInstanceRepository.findById(task.getStepInstanceId())
                .orElseThrow(() -> new ResourceNotFoundException("StepInstance", task.getStepInstanceId()));
        WorkflowInstance wfInst = workflowInstanceRepository.findById(stepInst.getWorkflowInstanceId())
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowInstance", stepInst.getWorkflowInstanceId()));
        Vendor vendor = vendorRepository.findById(wfInst.getEntityId())
                .orElseThrow(() -> new ResourceNotFoundException("Vendor", wfInst.getEntityId()));

        var mappingOpt = mappingRepository.findByScore(vendor.getCurrentRiskScore());
        if (mappingOpt.isEmpty())
            throw new BusinessException("NO_TEMPLATE_MAPPED", "No template mapped for this vendor's risk score");
        Long templateId = mappingOpt.get().getTemplateId();

        // Create OR reuse active cycle
        VendorAssessmentCycle cycle = cycleRepository
                .findByVendorIdOrderByCycleNo(vendor.getId()).stream()
                .filter(c -> "ACTIVE".equals(c.getStatus()))
                .reduce((a, b) -> b)
                .orElse(null);

        if (cycle == null) {
            long cycleNo = cycleRepository.countByVendorId(vendor.getId()) + 1;
            cycle = VendorAssessmentCycle.builder()
                    .tenantId(tenantId).vendorId(vendor.getId())
                    .cycleNo((int) cycleNo).triggeredAt(LocalDateTime.now())
                    .triggeredBy(userId)
                    .workflowInstanceId(wfInst.getId())
                    .status("ACTIVE")
                    .build();
            cycleRepository.save(cycle);
        } else {
            cycle.setWorkflowInstanceId(wfInst.getId());
            cycleRepository.save(cycle);
        }

        boolean assessmentExists = !assessmentRepository.findByCycleId(cycle.getId()).isEmpty();
        if (assessmentExists)
            throw new BusinessException("ASSESSMENT_ALREADY_EXISTS",
                    "Assessment already instantiated for this cycle.");

        // Create VendorAssessment
        VendorAssessment assessment = VendorAssessment.builder()
                .tenantId(tenantId).cycleId(cycle.getId()).vendorId(vendor.getId())
                .templateId(templateId).status("ASSIGNED")
                .build();
        assessmentRepository.save(assessment);

        // Create AssessmentTemplateInstance (snapshot)
        AssessmentTemplate template = templateRepository.findById(templateId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentTemplate", templateId));

        AssessmentTemplateInstance templateInstance = AssessmentTemplateInstance.builder()
                .tenantId(tenantId)
                .assessmentId(assessment.getId())
                .originalTemplateId(templateId)
                .templateNameSnapshot(template.getName())
                .templateVersionSnapshot(template.getVersion())
                .snapshottedAt(LocalDateTime.now())
                .build();
        templateInstanceRepository.save(templateInstance);

        // Snapshot sections → linked to templateInstance
        int questionCount = 0;
        List<TemplateSectionMapping> sectionMappings =
                templateSectionMappingRepository.findByTemplateIdOrderByOrderNo(templateId);

        for (TemplateSectionMapping tsm : sectionMappings) {
            AssessmentSection section = sectionRepository.findById(tsm.getSectionId())
                    .orElseThrow(() -> new ResourceNotFoundException("AssessmentSection", tsm.getSectionId()));

            AssessmentSectionInstance sectionInstance = AssessmentSectionInstance.builder()
                    .templateInstanceId(templateInstance.getId())
                    .originalSectionId(section.getId())
                    .sectionNameSnapshot(section.getName())
                    .sectionOrderNo(tsm.getOrderNo())
                    .build();
            sectionInstanceRepository.save(sectionInstance);

            List<SectionQuestionMapping> questionMappings =
                    sectionQuestionMappingRepository.findBySectionIdOrderByOrderNo(section.getId());

            for (SectionQuestionMapping sqm : questionMappings) {
                AssessmentQuestion q = questionRepository.findById(sqm.getQuestionId())
                        .orElseThrow(() -> new ResourceNotFoundException("AssessmentQuestion", sqm.getQuestionId()));

                AssessmentQuestionInstance qi = AssessmentQuestionInstance.builder()
                        .assessmentId(assessment.getId())
                        .sectionInstanceId(sectionInstance.getId())
                        .originalQuestionId(q.getId())
                        .questionTextSnapshot(q.getQuestionText())
                        .responseType(q.getResponseType())
                        // Default weight to 1.0 if template was created without setting it
                        .weight(sqm.getWeight() != null ? sqm.getWeight() : 1.0)
                        .isMandatory(sqm.isMandatory())
                        .orderNo(sqm.getOrderNo())
                        // Snapshot the tag at instantiation time — full isolation from future
                        // tag changes on the library question. GuardEvaluator reads this
                        // snapshot, never joins back to assessment_questions.
                        .questionTagSnapshot(q.getQuestionTag())
                        // Same snapshot rule as the tag above.
                        .requiresEvidence(q.isRequiresEvidence())
                        .build();
                questionInstanceRepository.save(qi);

                questionOptionMappingRepository.findByQuestionIdOrderByOrderNo(q.getId()).forEach(qom ->
                        optionRepository.findById(qom.getOptionId()).ifPresent(opt ->
                                optionInstanceRepository.save(AssessmentOptionInstance.builder()
                                        .questionInstanceId(qi.getId())
                                        .originalOptionId(opt.getId())
                                        .optionValue(opt.getOptionValue())
                                        .score(opt.getScore())
                                        .orderNo(qom.getOrderNo())
                                        .build())));
                questionCount++;
            }
        }

        // Auto-approve the current system task to advance the workflow
        TaskActionRequest actionReq = new TaskActionRequest();
        actionReq.setTaskInstanceId(taskId);
        actionReq.setActionType(ActionType.APPROVE);
        actionReq.setRemarks("Assessment assigned to vendor");
        WorkflowInstanceResponse wfResponse = workflowEngineService.performAction(actionReq, userId);

        List<Map<String, Object>> vendorTasks = wfResponse.getStepInstances() == null
                ? List.of()
                : wfResponse.getStepInstances().stream()
                  .flatMap(si -> si.getTaskInstances() == null ? java.util.stream.Stream.empty()
                                 : si.getTaskInstances().stream()
                                   .filter(t -> t.getStatus() == TaskStatus.PENDING))
                  .map(t -> Map.<String, Object>of(
                          "taskId",     t.getId(),
                          "assignedTo", t.getAssignedUserId()))
                  .toList();

        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(Map.of(
                "assessmentId",           assessment.getId(),
                "templateInstanceId",     templateInstance.getId(),
                "cycleId",                cycle.getId(),
                "vendorId",               vendor.getId(),
                "templateId",             templateId,
                "sectionsSnapshot",       sectionMappings.size(),
                "totalQuestionsSnapshot", questionCount,
                "vendorTasksCreated",     vendorTasks)));
    }

    // ── 9.2 Get Assessment ─────────────────────────────────────────────────────
    //
    // CHANGED: assertUserHasActiveTask() called before returning data.
    // Only users with a PENDING task on the current workflow step can view the assessment.
    //
    // EXCEPTION: when assessment.status == ASSIGNED, no vendor user has been
    // delegated a task yet — the assessment was just triggered and is waiting for
    // the first org→VRM delegation. The guard is skipped so the VRM can open the
    // assign page (to pick a CISO) without being blocked. There is nothing sensitive
    // to protect at ASSIGNED status: no answers, no review data, just template structure.
    // The hard guard still applies for submitAnswer() and reviewAssessment() where
    // real write access to responses/reviews is at stake.

    @GetMapping("/v1/assessments/{assessmentId}")
    @Operation(summary = "Get assessment details with progress (vendor view)")
    public ResponseEntity<ApiResponse<VendorAssessmentResponse>> getAssessment(
            @PathVariable Long assessmentId) {

        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        Long userId   = utilityService.getLoggedInDataContext().getId();

        VendorAssessment assessment = assessmentRepository.findByIdAndTenantId(assessmentId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("VendorAssessment", assessmentId));

        // ── READ ACCESS GUARD ────────────────────────────────────────────────
        // Skip when ASSIGNED: no vendor user has a task yet.
        // For all other statuses: allow anyone who has EVER had a task on this
        // workflow instance (PENDING, IN_PROGRESS, APPROVED, EXPIRED, DELEGATED).
        // This gives read-only access to participants after their task completes —
        // responders can still view their answers, CISO can see sections, etc.
        if (!"ASSIGNED".equals(assessment.getStatus())) {
            assertUserHasParticipated(assessment, userId, "view assessment");
        }

        Vendor vendor = vendorRepository.findById(assessment.getVendorId())
                .orElseThrow(() -> new ResourceNotFoundException("Vendor", assessment.getVendorId()));

        String templateName = templateInstanceRepository.findByAssessmentId(assessmentId)
                .map(AssessmentTemplateInstance::getTemplateNameSnapshot)
                .orElseGet(() -> templateRepository.findById(assessment.getTemplateId())
                        .map(AssessmentTemplate::getName).orElse(null));

        List<AssessmentQuestionInstance> allQs =
                questionInstanceRepository.findByAssessmentIdOrderByOrderNo(assessmentId);
        long answeredViaResponse = responseRepository.countAnsweredByAssessmentId(assessmentId);

        // FIX: bulk-count all FILE_UPLOAD attachments in one GROUP BY query instead of
        // calling countActiveAttachments() once per FILE_UPLOAD question (N round-trips).
        List<Long> fileUploadQiIds = allQs.stream()
                .filter(qi -> "FILE_UPLOAD".equals(qi.getResponseType()))
                .map(AssessmentQuestionInstance::getId)
                .toList();
        Map<Long, Long> fileAttachCounts = new HashMap<>();
        if (!fileUploadQiIds.isEmpty()) {
            documentLinkRepository.countActiveAttachmentsBulk("QUESTION_RESPONSE", fileUploadQiIds)
                    .forEach(row -> fileAttachCounts.put((Long) row[0], (Long) row[1]));
        }
        long answeredViaFile = allQs.stream()
                .filter(qi -> "FILE_UPLOAD".equals(qi.getResponseType()))
                .filter(qi -> fileAttachCounts.getOrDefault(qi.getId(), 0L) > 0)
                .count();
        long answered  = answeredViaResponse + answeredViaFile;
        long mandatory = allQs.stream().filter(AssessmentQuestionInstance::isMandatory).count();
        int  pct       = allQs.isEmpty() ? 0 : (int) (answered * 100 / allQs.size());

        // Fetch cycle for cycleNo and workflowInstanceId
        VendorAssessmentCycle cycle = cycleRepository.findById(assessment.getCycleId()).orElse(null);

        return ResponseEntity.ok(ApiResponse.success(VendorAssessmentResponse.builder()
                // id mirrors assessmentId — the generic detail page reads entity.id.
                .id(assessment.getId())
                .assessmentId(assessment.getId())
                .vendorId(vendor.getId())
                .vendorName(vendor.getName())
                .templateName(templateName)
                .status(assessment.getStatus())
                .cycleNo(cycle != null ? cycle.getCycleNo() : null)
                .workflowInstanceId(cycle != null ? cycle.getWorkflowInstanceId() : null)
                .totalEarnedScore(assessment.getTotalEarnedScore())
                .totalPossibleScore(assessment.getTotalPossibleScore())
                .riskRating(assessment.getRiskRating())
                .reviewFindings(assessment.getReviewFindings())
                .submittedAt(assessment.getSubmittedAt())
                .completedAt(assessment.getCompletedAt())
                .reportUrl(assessment.getReportUrl())
                .progress(Map.of(
                        "totalQuestions",     allQs.size(),
                        "answered",           answered,
                        "mandatoryQuestions", mandatory,
                        "percentComplete",    pct))
                .sections(buildSectionInstances(assessmentId))
                .build()));
    }

    // ── List vendor assessments (logic unchanged) ──────────────────────────────

    @GetMapping("/v1/vendors/{vendorId}/assessments")
    @Operation(summary = "List assessments for a specific vendor — excludes CANCELLED by default")
    public ResponseEntity<ApiResponse<List<VendorAssessmentResponse>>> getVendorAssessments(
            @PathVariable Long vendorId,
            @RequestParam(required = false, defaultValue = "false") boolean includeCancelled) {

        // FIXED: exclude CANCELLED assessments by default.
        // Stale assessments from a Cancel & Restart are marked CANCELLED so they
        // no longer appear alongside the fresh instance. Pass ?includeCancelled=true
        // to see them (audit / admin view).
        List<VendorAssessmentResponse> result = assessmentRepository.findByVendorId(vendorId)
                .stream()
                .filter(a -> includeCancelled || !"CANCELLED".equals(a.getStatus()))
                .map(a -> {
                    String tName = templateInstanceRepository.findByAssessmentId(a.getId())
                            .map(AssessmentTemplateInstance::getTemplateNameSnapshot)
                            .orElseGet(() -> templateRepository.findById(a.getTemplateId())
                                    .map(AssessmentTemplate::getName).orElse(null));
                    long answered = responseRepository.countAnsweredByAssessmentId(a.getId());
                    long total    = questionInstanceRepository.countByAssessmentId(a.getId());
                    int  pct      = total > 0 ? (int)(answered * 100 / total) : 0;
                    return VendorAssessmentResponse.builder()
                            // id mirrors assessmentId — the generic detail page reads entity.id.
                            .id(a.getId())
                            .assessmentId(a.getId())
                            .vendorId(a.getVendorId())
                            .templateName(tName)
                            .status(a.getStatus())
                            .submittedAt(a.getSubmittedAt())
                            .progress(Map.of(
                                    "totalQuestions",  total,
                                    "answered",        answered,
                                    "percentComplete", pct))
                            .build();
                })
                .toList();
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    // ── 9.5 Submit Answer ──────────────────────────────────────────────────────
    //
    // CHANGED: assertUserHasActiveTask() called before saving any response.
    // Only users with an active task can submit answers.

    /**
     * Load an assessment, or refuse — the ONLY way this controller should
     * reach one by id.
     *
     * -- WHY THIS EXISTS ------------------------------------------------------
     *
     * Fourteen endpoints here did
     *
     *     assessmentRepository.findById(assessmentId)
     *             .orElseThrow(() -> new ResourceNotFoundException(...));
     *
     * and nothing else. Assessment ids are one global sequence, so any
     * authenticated user holding the relevant assessment permission in their
     * OWN organisation could pass another organisation's id and act on it:
     * consolidate its scores, write its findings, set its risk rating, submit
     * on the CISO's behalf, approve it. For a TPRM product that is the
     * customer's vendor risk position, editable by a stranger.
     *
     * assign-review-lead already did this correctly, checking both the tenant
     * and the task owner. This is that check, written once, where every caller
     * gets it instead of every caller having to remember it.
     *
     * -- WHAT IT DOES NOT DO --------------------------------------------------
     *
     * It answers "is this assessment yours", not "may you do this to it".
     * Per-action authority stays exactly where it is: the workflow task check,
     * the section gate, assessment.findings.edit and the rest are untouched.
     * This closes the tenant boundary and nothing else, so no existing
     * permission behaviour changes.
     *
     * -- 404, NOT 403 ---------------------------------------------------------
     *
     * A cross-tenant id reads as missing. "Forbidden" would confirm the id
     * exists, which turns these endpoints into a way to count and probe
     * another customer's assessments.
     */
    private VendorAssessment loadAssessmentInTenant(Long assessmentId) {
        VendorAssessment assessment = assessmentRepository.findById(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("VendorAssessment", assessmentId));
        permissionGate.requireSameTenant(
                assessment.getTenantId(),
                utilityService.getLoggedInDataContext().getTenantId());
        return assessment;
    }

    @PostMapping("/v1/assessments/{assessmentId}/responses")
    @Transactional
    @Operation(summary = "Submit or update answer to a question")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submitAnswer(
            @PathVariable Long assessmentId,
            @Valid @RequestBody AnswerRequest req) {

        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        Long userId   = utilityService.getLoggedInDataContext().getId();

        VendorAssessment assessment = loadAssessmentInTenant(assessmentId);

        // ── STEP-GATED ACCESS GUARD ───────────────────────────────────────────
        assertUserHasActiveTask(assessment, userId, "submit answer");

        // Section-level lock: if the question's section is submitted, block edits.
        // BYPASS: if the user has an open action item for this question (revision request
        // or KashiGuard finding), the section lock is lifted — they were explicitly sent
        // back to fix this answer. Blocking them defeats the purpose of the action item.
        if (req.getQuestionInstanceId() != null) {
            questionInstanceRepository.findById(req.getQuestionInstanceId()).ifPresent(qi -> {
                sectionInstanceRepository.findById(qi.getSectionInstanceId()).ifPresent(si -> {
                    if (si.getSubmittedAt() != null) {
                        // Check if user has an open obligation for this specific question
                        boolean hasOpenObligation = !actionItemRepository.findAll(
                                ActionItemSpecification.forTenant(tenantId)
                                        .and(ActionItemSpecification.assignedTo(userId))
                                        .and(ActionItemSpecification.forEntity(
                                                ActionItem.EntityType.QUESTION_RESPONSE, qi.getId()))
                                        .and(ActionItemSpecification.open())
                        ).isEmpty();

                        if (!hasOpenObligation) {
                            throw new BusinessException("SECTION_SUBMITTED",
                                    "Section is submitted and locked. Ask CISO/VRM to reopen it.",
                                    HttpStatus.FORBIDDEN);
                        }
                        log.info("[SECTION-LOCK] Bypass for open obligation | userId={} | qi={} | si={}",
                                userId, qi.getId(), si.getId());
                    }
                });
            });
        }

        if (!"ASSIGNED".equals(assessment.getStatus()) && !"IN_PROGRESS".equals(assessment.getStatus()))
            throw new BusinessException("ASSESSMENT_NOT_EDITABLE",
                    "Cannot edit assessment in status: " + assessment.getStatus());
        if ("ASSIGNED".equals(assessment.getStatus())) {
            assessment.setStatus("IN_PROGRESS");
            assessmentRepository.save(assessment);
        }

        AssessmentResponse response = responseRepository
                .findFirstByAssessmentIdAndQuestionInstanceIdOrderByIdDesc(assessmentId, req.getQuestionInstanceId())
                .orElse(AssessmentResponse.builder()
                        .tenantId(tenantId)
                        .assessmentId(assessmentId)
                        .questionInstanceId(req.getQuestionInstanceId())
                        .build());

        // ── INDUSTRY-STANDARD SCORING ──────────────────────────────────────
        //
        // scoreEarned stores the NORMALISED WEIGHTED CONTRIBUTION, not the raw
        // option score. This keeps compliance % bounded to 0–100% regardless of
        // how option scores are configured in the template.
        //
        // Formula (same as ServiceNow GRC / OneTrust / Archer):
        //   SINGLE_CHOICE: scoreEarned = (selectedScore / maxOptionScore) × weight
        //   MULTI_CHOICE:  scoreEarned = (sumSelectedScores / sumAllOptionScores) × weight
        //   TEXT / DATE / NUMERIC / FILE: binary — answered = weight, not answered = 0
        //
        // totalPossible = SUM(weight) — already correct, weight is the ceiling
        // totalEarned   = SUM(scoreEarned) — always ≤ totalPossible
        // compliance %  = totalEarned / totalPossible × 100 — always 0–100%
        //
        // Raw option scores are still visible in option display (for the reviewer
        // to see "3/5 pts" per question) — they are NOT used in aggregation.

        AssessmentQuestionInstance qi = questionInstanceRepository
                .findById(req.getQuestionInstanceId())
                .orElse(null);
        double weight = (qi != null && qi.getWeight() != null) ? qi.getWeight() : 1.0;

        if (req.getSelectedOptionInstanceIds() != null && !req.getSelectedOptionInstanceIds().isEmpty()) {
            // ── MULTI_CHOICE — REPLACE semantics ────────────────────────────
            // The frontend sends the COMPLETE set of selected options on every
            // toggle. We replace the stored set entirely rather than toggling
            // individual IDs, which eliminates the read-modify-write race that
            // caused "always 2 selected" when rapid clicks produced concurrent
            // requests each reading stale state and overwriting each other.
            Set<Long> existing = new LinkedHashSet<>(
                    req.getSelectedOptionInstanceIds());
            try {
                response.setResponseText(new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(existing.stream().sorted().toList()));
            } catch (Exception e) {
                response.setResponseText(existing.toString());
            }
            response.setSelectedOptionInstanceId(req.getSelectedOptionInstanceIds().get(0));

            // Normalised multi-choice score: sumSelected / sumAll × weight
            double sumAll = optionInstanceRepository.sumScoreByQuestionInstanceId(req.getQuestionInstanceId());
            if (sumAll > 0) {
                double sumSelected = existing.stream()
                        .mapToDouble(id -> optionInstanceRepository.findById(id)
                                .map(o -> o.getScore() != null ? o.getScore() : 0.0)
                                .orElse(0.0))
                        .sum();
                response.setScoreEarned((sumSelected / sumAll) * weight);
            } else {
                // No option scores configured — fall back to binary (any selection = full weight)
                response.setScoreEarned(existing.isEmpty() ? 0.0 : weight);
            }

        } else {
            // ── SINGLE_CHOICE, TEXT, NUMERIC, DATE, FILE ─────────────────────
            response.setSelectedOptionInstanceId(req.getSelectedOptionInstanceId());
            response.setResponseText(req.getResponseText());

            if (req.getSelectedOptionInstanceId() != null) {
                // SINGLE_CHOICE: normalised = (selectedScore / maxScore) × weight
                AssessmentOptionInstance selectedOpt = optionInstanceRepository
                        .findById(req.getSelectedOptionInstanceId()).orElse(null);
                if (selectedOpt != null && selectedOpt.getScore() != null) {
                    double maxScore = optionInstanceRepository
                            .maxScoreByQuestionInstanceId(req.getQuestionInstanceId());
                    if (maxScore > 0) {
                        response.setScoreEarned((selectedOpt.getScore() / maxScore) * weight);
                    } else {
                        // Options exist but no scores configured — full weight for answering
                        response.setScoreEarned(weight);
                    }
                } else {
                    // Option has no score — full weight for answering (participation credit)
                    response.setScoreEarned(weight);
                }
            } else if (req.getResponseText() != null && !req.getResponseText().isBlank()) {
                // TEXT / NUMERIC / DATE — binary: answered = full weight
                response.setScoreEarned(weight);
            }
            // FILE_UPLOAD: scored separately via DocumentLink; leave scoreEarned null here
        }
        response.setSubmittedBy(userId);
        response.setSubmittedAt(LocalDateTime.now());
        // Use native INSERT ... ON DUPLICATE KEY UPDATE instead of save() + try-catch.
        //
        // WHY NOT try-catch: when save() throws DataIntegrityViolationException inside
        // a @Transactional method, Hibernate marks the session "rollback-only".
        // Any subsequent query in the same transaction (the findFirstBy... retry) then
        // triggers a flush of the broken entity (id=null) → AssertionFailure crash.
        //
        // The native upsert is atomic at the DB level — no exception, no session
        // poisoning, no race condition. If two concurrent clicks both arrive:
        //   - First: INSERT new row
        //   - Second: hits duplicate key → UPDATE existing row instead
        // Both succeed. Hibernate session stays clean throughout.
        responseRepository.upsertResponse(
                tenantId,
                assessmentId,
                req.getQuestionInstanceId(),
                response.getResponseText(),
                response.getSelectedOptionInstanceId(),
                response.getScoreEarned(),
                userId,
                response.getSubmittedAt()
        );

        // KashiGuard: evaluate answer against guard rules (async, non-blocking)
        // Uses the outer `qi` already fetched above for scoring — no second DB lookup.
        if (qi != null) {
            String navCtx = String.format(
                    "{\"assigneeRoute\":\"/vendor/assessments/%d/fill?openWork=1\","
                            + "\"reviewerRoute\":\"/vendor/assessments/%d/responder-review\","
                            + "\"questionInstanceId\":%d}",
                    assessment.getId(), assessment.getId(), qi.getId());
            // Resolve selected option text for SINGLE/MULTI_CHOICE so OPTION_SELECTED rules
            // match against "No"/"Never" etc — not raw option IDs.
            List<String> selectedOptionValues = new ArrayList<>();
            if ("SINGLE_CHOICE".equals(qi.getResponseType())
                    && response.getSelectedOptionInstanceId() != null) {
                optionInstanceRepository.findById(response.getSelectedOptionInstanceId())
                        .map(AssessmentOptionInstance::getOptionValue)
                        .ifPresent(selectedOptionValues::add);
            } else if ("MULTI_CHOICE".equals(qi.getResponseType())
                    && response.getResponseText() != null
                    && response.getResponseText().startsWith("[")) {
                try {
                    Long[] ids = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(response.getResponseText(), Long[].class);
                    for (Long optId : ids) {
                        optionInstanceRepository.findById(optId)
                                .map(AssessmentOptionInstance::getOptionValue)
                                .ifPresent(selectedOptionValues::add);
                    }
                } catch (Exception ignored) {}
            }
            // Evidence and an owner, the same as the submit sweep passes. Without
            // them a real-time save raised findings over answers that carried
            // evidence, and raised them with nobody named — so they could not be
            // escalated, and the sweep's idempotence kept the ownerless copy.
            Long guardAssignee = qi.getAssignedUserId();
            if (guardAssignee == null && qi.getSectionInstanceId() != null) {
                guardAssignee = sectionInstanceRepository.findById(qi.getSectionInstanceId())
                        .map(AssessmentSectionInstance::getAssignedUserId).orElse(null);
            }
            if (guardAssignee == null) guardAssignee = userId;
            boolean hasEvidence = documentLinkRepository.countActiveAttachments(
                    "QUESTION_RESPONSE", qi.getId()) > 0;
            guardEvaluator.evaluate(new ModuleSubmitEvent.QuestionContext(
                    qi.getQuestionTagSnapshot(),
                    qi.getId(),
                    response.getResponseText(),
                    hasEvidence,
                    response.getScoreEarned(),
                    navCtx,
                    selectedOptionValues.isEmpty() ? null : selectedOptionValues,
                    guardAssignee), tenantId);
        }

        // ── Re-answer: transition action items to PENDING_REVIEW ────────────
        // When contributor re-answers, signal "ball is in reviewer's court".
        // OPEN or IN_PROGRESS → PENDING_REVIEW (not auto-resolved — reviewer must accept).
        // Notification flows through ActionItemService lifecycle (scalable).
        final Long questionInstanceId = req.getQuestionInstanceId();
        if (questionInstanceId != null) {
            actionItemRepository.findAll(
                    ActionItemSpecification.forTenant(tenantId)
                            .and(ActionItemSpecification.assignedTo(userId))
                            .and(ActionItemSpecification.forEntity(
                                    ActionItem.EntityType.QUESTION_RESPONSE, questionInstanceId))
                            .and(ActionItemSpecification.open())
            ).forEach(ai -> {
                if (ai.getStatus() != ActionItem.Status.OPEN
                        && ai.getStatus() != ActionItem.Status.IN_PROGRESS) return;

                // ── CONTRIBUTOR_ASSIGNMENT: STARTED, NOT FINISHED ───────────
                //
                // This used to resolve the item outright, on the reasoning that
                // "answering the question = work done". It is not: between
                // answering and locking the section the contributor can still
                // change their mind, and resolving on the first keystroke meant
                //
                //   * their inbox emptied before they had finished,
                //   * the responder saw "done" on an answer still being edited,
                //   * and the entry they would come back through was gone.
                //
                // The obligation now closes where the person says they are
                // finished — contributorSubmitSection, the control the UI calls
                // "Lock my answers". Answering moves it to IN_PROGRESS, which is
                // the honest state: started, still mine.
                //
                // REVIEWER_ASSIGNMENT is deliberately NOT changed to match. A
                // verdict is a judgement rather than a draft, and the assistant
                // has no equivalent lock gesture, so resolving on evaluate stays
                // correct there.
                if ("CONTRIBUTOR_ASSIGNMENT".equals(ai.getRemediationType())) {
                    if (ai.getStatus() == ActionItem.Status.OPEN) {
                        ai.setStatus(ActionItem.Status.IN_PROGRESS);
                        actionItemRepository.save(ai);
                    }
                    return; // not a pending-review item either
                }

                boolean isRemediation = "REMEDIATION_REQUEST".equals(ai.getRemediationType());

                // Transition to the appropriate pending status
                ai.setStatus(isRemediation
                        ? ActionItem.Status.PENDING_VALIDATION
                        : ActionItem.Status.PENDING_REVIEW);
                actionItemRepository.save(ai);

                // Notify the person waiting for this — always resolutionReservedFor, fall back to createdBy
                Long reviewerId = ai.getResolutionReservedFor() != null
                        ? ai.getResolutionReservedFor() : ai.getCreatedBy();
                if (reviewerId != null && reviewerId != 0L && !reviewerId.equals(userId)) {
                    String uname = userRepository.findById(userId)
                            .map(u -> {
                                String fn = u.getFirstName() != null ? u.getFirstName() : "";
                                String ln = u.getLastName()  != null ? u.getLastName()  : "";
                                String full = (fn + " " + ln).trim();
                                return full.isEmpty() ? u.getEmail() : full;
                            }).orElse("A contributor");

                    String notifType = isRemediation
                            ? "REMEDIATION_PENDING_VALIDATION"
                            : "ACTION_ITEM_PENDING_REVIEW";
                    String notifMsg  = isRemediation
                            ? uname + " submitted remediation for validation: "
                              + ai.getTitle().substring(0, Math.min(80, ai.getTitle().length()))
                            : uname + " submitted for review: "
                              + ai.getTitle().substring(0, Math.min(80, ai.getTitle().length()));

                    notificationService.send(reviewerId, notifType, notifMsg,
                            "QUESTION_RESPONSE", questionInstanceId);
                }

                log.info("[ACTION-ITEM] → {} after re-answer | id={} | qi={} | type={}",
                        ai.getStatus(), ai.getId(), questionInstanceId,
                        ai.getRemediationType() != null ? ai.getRemediationType() : "REVISION_REQUEST");
            });
        }

        // upsertResponse() is a void native query — it does not update the JPA entity's ID.
        // Re-fetch the row so we can return the real responseId to the client.
        Long responseId = responseRepository
                .findFirstByAssessmentIdAndQuestionInstanceIdOrderByIdDesc(assessmentId, req.getQuestionInstanceId())
                .map(AssessmentResponse::getId)
                .orElse(null);

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "responseId",         responseId != null ? responseId : 0L,
                "assessmentId",       assessmentId,
                "questionInstanceId", req.getQuestionInstanceId(),
                "scoreEarned",        response.getScoreEarned() != null ? response.getScoreEarned() : 0.0)));
    }

    // ── 9.6 Add Comment (logic unchanged) ─────────────────────────────────────

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/v1/assessments/responses/{responseId}/comments")
    @Operation(summary = "Add a comment to a response")
    public ResponseEntity<ApiResponse<CommentResponse>> addComment(
            @PathVariable Long responseId,
            @Valid @RequestBody CommentRequest req) {

        Long userId   = utilityService.getLoggedInDataContext().getId();
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        responseRepository.findById(responseId)
                .orElseThrow(() -> new ResourceNotFoundException("AssessmentResponse", responseId));

        QuestionComment comment = QuestionComment.builder()
                .responseId(responseId)
                .commentText(req.getCommentText())
                .commentedBy(userId)
                .tenantId(tenantId)
                .build();
        commentRepository.save(comment);

        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(
                CommentResponse.builder()
                        .commentId(comment.getId())
                        .commentText(comment.getCommentText())
                        .commentedBy(userId)
                        .createdAt(comment.getCreatedAt())
                        .build()));
    }

    // ── 9.7 Submit Assessment (logic unchanged) ────────────────────────────────

    @PostMapping("/v1/assessments/{assessmentId}/submit")
    @Transactional
    @Operation(summary = "Vendor submits complete assessment for review")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submitAssessment(
            @PathVariable Long assessmentId,
            @Valid @RequestBody AssessmentSubmitRequest req) {

        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        Long userId   = utilityService.getLoggedInDataContext().getId();

        VendorAssessment assessment = assessmentRepository.findByIdAndTenantId(assessmentId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("VendorAssessment", assessmentId));

        // No mandatory-question validation — CISO can publish with any number answered.
        // Partial submissions are allowed by design.
        double totalEarned = responseRepository.sumScoreByAssessmentId(assessmentId);
        assessment.setStatus("SUBMITTED");
        assessment.setSubmittedBy(userId);
        assessment.setSubmittedAt(LocalDateTime.now());
        assessment.setTotalEarnedScore(totalEarned);
        assessmentRepository.save(assessment);

        // Guard: taskId must be provided and valid
        if (req.getTaskId() == null) {
            throw new BusinessException("TASK_ID_REQUIRED",
                    "taskId is required to submit assessment and advance the workflow");
        }

        // Gap 3: fire domain event — let compound task gate handle section completion and auto-approve.
        // TaskSectionCompletionService.onSectionEvent() matches "ASSESSMENT_SUBMITTED" against
        // snap_completion_event, marks the section complete, and auto-approves the task when all
        // required sections are done. This is the correct contract for every module.
        eventPublisher.publishEvent(com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                "ASSESSMENT_SUBMITTED",
                req.getTaskId(),
                userId,
                "VENDOR_ASSESSMENT",
                assessmentId));

        // Fallback: if the step has no compound sections configured (workflow_step_sections is empty
        // for this step), onSectionEvent() finds no matching snap_completion_event and does nothing.
        // In that case fall back to direct approve so existing workflows without sections keep working.
        // Remove this block once all blueprints have sections configured.
        if (!sectionCompletionService.hasSections(req.getTaskId())) {
            log.warn("[ASSESSMENT] Step has no compound sections — falling back to direct APPROVE | taskId={}",
                    req.getTaskId());
            TaskActionRequest actionReq = new TaskActionRequest();
            actionReq.setTaskInstanceId(req.getTaskId());
            actionReq.setActionType(ActionType.APPROVE);
            actionReq.setRemarks(req.getRemarks() != null ? req.getRemarks() : "Assessment submitted");
            workflowEngineService.performAction(actionReq, userId);
        }

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "assessmentId",     assessmentId,
                "status",           "SUBMITTED",
                "submittedAt",      assessment.getSubmittedAt(),
                "totalEarnedScore", totalEarned)));
    }

    // ── 10.1 Review Assessment ─────────────────────────────────────────────────
    //
    // CHANGED: assertUserHasActiveTask() called before returning data.
    // Only org reviewers with an active task on the review step can access this.

    @GetMapping("/v1/assessments/{assessmentId}/review")
    @Operation(summary = "Org reviewer retrieves full submitted assessment with scores")
    public ResponseEntity<ApiResponse<VendorAssessmentResponse>> reviewAssessment(
            @PathVariable Long assessmentId) {

        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        Long userId   = utilityService.getLoggedInDataContext().getId();

        VendorAssessment assessment = assessmentRepository.findByIdAndTenantId(assessmentId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("VendorAssessment", assessmentId));

        // ── STEP-GATED ACCESS GUARD ───────────────────────────────────────────
        // COMPLETED assessments are read-only — allow any participant (past or present).
        // Active steps still require an active task to prevent premature access.
        //
        // This is also what the report page reads. Once the CISO assigns the
        // rating their task is done and the workflow sits on the admin's
        // sign-off — not COMPLETED, and no live task for the CISO — so the
        // report they had just approved came back 403, shown as "Report not
        // found". Someone who has worked this assessment may read it at any
        // point; the live-task rule still applies to everyone else.
        //
        // And once a report has been generated it is a published document:
        // its card shows on the Reports tab and the Reports page to everyone
        // who can see the assessment (this tenant — the lookup above already
        // enforces that), so opening it must not then be refused.
        boolean reportPublished = reportRepository.countByAssessmentId(assessmentId) > 0;
        if (reportPublished) {
            log.debug("[ASSESSMENT-GUARD] Report generated — readable in tenant | assessmentId={} | userId={}",
                    assessmentId, userId);
        } else if ("COMPLETED".equals(assessment.getStatus())) {
            assertUserHasParticipated(assessment, userId, "view completed assessment");
        } else {
            try {
                assertUserHasActiveTask(assessment, userId, "review assessment");
            } catch (BusinessException noLiveTask) {
                assertUserHasParticipated(assessment, userId, "view assessment report");
            }
        }

        if ("SUBMITTED".equals(assessment.getStatus())) {
            assessment.setStatus("UNDER_REVIEW");
            assessmentRepository.save(assessment);
        }

        Vendor vendor = vendorRepository.findById(assessment.getVendorId())
                .orElseThrow(() -> new ResourceNotFoundException("Vendor", assessment.getVendorId()));

        String templateName = templateInstanceRepository.findByAssessmentId(assessmentId)
                .map(AssessmentTemplateInstance::getTemplateNameSnapshot)
                .orElseGet(() -> templateRepository.findById(assessment.getTemplateId())
                        .map(AssessmentTemplate::getName).orElse(null));

        List<AssessmentQuestionInstance> allQs =
                questionInstanceRepository.findByAssessmentIdOrderByOrderNo(assessmentId);

        // Fetch cycle for workflowInstanceId — needed by report page audit trail
        VendorAssessmentCycle reviewCycle = cycleRepository.findById(assessment.getCycleId()).orElse(null);

        return ResponseEntity.ok(ApiResponse.success(VendorAssessmentResponse.builder()
                // id mirrors assessmentId — the generic detail page reads entity.id.
                .id(assessment.getId())
                .assessmentId(assessment.getId())
                .vendorId(vendor.getId())
                .vendorName(vendor.getName())
                .templateName(templateName)
                .status(assessment.getStatus())
                .cycleNo(reviewCycle != null ? reviewCycle.getCycleNo() : null)
                .workflowInstanceId(reviewCycle != null ? reviewCycle.getWorkflowInstanceId() : null)
                .riskRating(assessment.getRiskRating())
                .reviewFindings(assessment.getReviewFindings())
                .totalEarnedScore(assessment.getTotalEarnedScore())
                .totalPossibleScore(assessment.getTotalPossibleScore())
                .openRemediationCount(assessment.getOpenRemediationCount() != null
                        ? assessment.getOpenRemediationCount().intValue() : 0)
                .submittedAt(assessment.getSubmittedAt())
                .completedAt(assessment.getCompletedAt())
                .progress(Map.of(
                        "totalQuestions",    allQs.size(),
                        "answered",          responseRepository.countAnsweredByAssessmentId(assessmentId),
                        "totalEarnedScore",  responseRepository.sumReviewerAdjustedScoreByAssessmentId(assessmentId)))
                .sections(buildSectionInstances(assessmentId))
                .build()));
    }

    // ── 10.2 List Assessments (logic unchanged) ────────────────────────────────

    @GetMapping("/v1/assessments")
    @Operation(summary = "List vendor assessments for the tenant — excludes CANCELLED by default, filterable by status")
    public ResponseEntity<ApiResponse<PaginatedResponse<VendorAssessmentResponse>>> listAssessments(
            @RequestParam Map<String, String> allParams) {

        User loggedInUser   = utilityService.getLoggedInDataContext();
        Long tenantId       = loggedInUser.getTenantId();
        // Vendor-side users are always scoped to their own vendor.
        // Org/System users see all vendors in the tenant.
        Long callerVendorId = loggedInUser.getVendorId();

        return ResponseEntity.ok(ApiResponse.success(dbRepository.findAllBulk(
                VendorAssessment.class,
                utilityService.getpageDetails(allParams),
                (cb, root) -> {
                    List<Predicate> preds = new ArrayList<>();
                    preds.add(cb.equal(root.get("tenantId"), tenantId));
                    // Vendor scoping — prevent cross-vendor data leakage
                    if (callerVendorId != null) {
                        preds.add(cb.equal(root.get("vendorId"), callerVendorId));
                    }
                    String status = allParams.get("status");
                    if (status != null) {
                        // Explicit status filter — show exactly what was requested,
                        // including CANCELLED (allows audit/admin to view stale ones)
                        preds.add(cb.equal(root.get("status"), status));
                    } else {
                        // Default: exclude CANCELLED so stale assessments from a
                        // Cancel & Restart don't pollute the active list view.
                        //
                        // isNull OR notEqual, not notEqual alone. SQL is
                        // three-valued: `status <> 'CANCELLED'` evaluates to
                        // NULL — not TRUE — for a row whose status is NULL, so
                        // the row fails the predicate and disappears. The column
                        // is nullable (VendorAssessment.status has no
                        // nullable = false), so any assessment created by SQL,
                        // or built around the @Builder.Default, vanished from
                        // the list entirely.
                        //
                        // Worse, it vanished INVISIBLY: DbRepository.count
                        // re-runs the same predicates, so the footer total
                        // agreed with the rows and there was nothing on screen
                        // to say anything was missing.
                        preds.add(cb.or(
                                cb.isNull(root.get("status")),
                                cb.notEqual(root.get("status"), "CANCELLED")));
                    }
                    return preds;
                },
                (cb, root) -> Map.of("status", root.get("status"), "submittedAt", root.get("submittedAt")),
                page -> {
                    // ── Resolve everything the page needs in bulk ────────────────
                    // This used to be a per-row mapper doing 4-6 queries per
                    // assessment — 40-60 sequential round trips for a page of 10, to
                    // produce a 3KB response. Now it is a fixed ~6 queries per page.
                    List<Long> aIds = page.stream().map(VendorAssessment::getId).toList();

                    Map<Long, Vendor> vendorById = vendorRepository.findAllById(
                                    page.stream().map(VendorAssessment::getVendorId)
                                            .filter(Objects::nonNull)
                                            .collect(java.util.stream.Collectors.toSet()))
                            .stream().collect(java.util.stream.Collectors.toMap(Vendor::getId, v -> v));

                    Map<Long, String> templateNameByAssessment = templateInstanceRepository
                            .findByAssessmentIdIn(aIds).stream()
                            .filter(ti -> ti.getTemplateNameSnapshot() != null)
                            .collect(java.util.stream.Collectors.toMap(
                                    AssessmentTemplateInstance::getAssessmentId,
                                    AssessmentTemplateInstance::getTemplateNameSnapshot,
                                    (x, y) -> x));

                    // Fallback to the template itself only for assessments with no
                    // snapshot — usually none, so usually zero extra queries.
                    Map<Long, String> templateNameById = new HashMap<>();
                    Set<Long> missingTemplateIds = page.stream()
                            .filter(a -> !templateNameByAssessment.containsKey(a.getId()))
                            .map(VendorAssessment::getTemplateId)
                            .filter(Objects::nonNull)
                            .collect(java.util.stream.Collectors.toSet());
                    if (!missingTemplateIds.isEmpty()) {
                        templateRepository.findAllById(missingTemplateIds)
                                .forEach(tpl -> templateNameById.put(tpl.getId(), tpl.getName()));
                    }

                    // Cycle numbers. The list column "Cycle" was blank because the
                    // list builder never set cycleNo — the detail builder resolves
                    // it (line ~360) but the list does not, and the column showed a
                    // dash for every row. Distinct cycle ids only, so a page of ten
                    // assessments from three cycles costs one query for three rows.
                    Map<Long, Integer> cycleNoById = new HashMap<>();
                    Set<Long> cycleIds = page.stream()
                            .map(VendorAssessment::getCycleId)
                            .filter(Objects::nonNull)
                            .collect(java.util.stream.Collectors.toSet());
                    if (!cycleIds.isEmpty()) {
                        cycleRepository.findAllById(cycleIds)
                                .forEach(c -> cycleNoById.put(c.getId(), c.getCycleNo()));
                    }

                    Map<Long, Long> answeredByAssessment = new HashMap<>();
                    responseRepository.countAnsweredByAssessmentIdIn(aIds)
                            .forEach(r -> answeredByAssessment.put((Long) r[0], ((Number) r[1]).longValue()));

                    Map<Long, Long> totalByAssessment = new HashMap<>();
                    questionInstanceRepository.countByAssessmentIdIn(aIds)
                            .forEach(r -> totalByAssessment.put((Long) r[0], ((Number) r[1]).longValue()));

                    // Only needed for assessments with no persisted score — grouped
                    // so the worst case is still two queries, not two per row.
                    Map<Long, Double> weightByAssessment = new HashMap<>();
                    Map<Long, Double> earnedByAssessment = new HashMap<>();
                    List<Long> needLiveScore = page.stream()
                            .filter(a -> a.getTotalPossibleScore() == null || a.getTotalEarnedScore() == null)
                            .map(VendorAssessment::getId).toList();
                    if (!needLiveScore.isEmpty()) {
                        questionInstanceRepository.sumWeightByAssessmentIdIn(needLiveScore)
                                .forEach(r -> weightByAssessment.put((Long) r[0],
                                        r[1] == null ? 0.0 : ((Number) r[1]).doubleValue()));
                        responseRepository.sumReviewerAdjustedScoreByAssessmentIdIn(needLiveScore)
                                .forEach(r -> earnedByAssessment.put((Long) r[0],
                                        r[1] == null ? 0.0 : ((Number) r[1]).doubleValue()));
                    }

                    return page.stream().map(a -> {
                        Vendor vendor   = vendorById.get(a.getVendorId());
                        String tName    = templateNameByAssessment.containsKey(a.getId())
                                ? templateNameByAssessment.get(a.getId())
                                : templateNameById.get(a.getTemplateId());
                        long answered = answeredByAssessment.getOrDefault(a.getId(), 0L);
                        long total    = totalByAssessment.getOrDefault(a.getId(), 0L);
                        int  pct      = total > 0 ? (int) (answered * 100 / total) : 0;

                        // totalPossibleScore = SUM(weight) across all questions.
                        // With normalised scoring, scoreEarned is (optScore/maxOptScore)×weight,
                        // so SUM(scoreEarned)/SUM(weight) is always bounded 0–100%.
                        // Use persisted value if available (post step-12), else compute live.
                        // FIX: sumWeightByAssessmentId() does a single DB SUM instead of
                        // loading all question instances into memory to stream-sum weight.
                        double totalPossible = a.getTotalPossibleScore() != null
                                ? a.getTotalPossibleScore()
                                : weightByAssessment.getOrDefault(a.getId(), 0.0);
                        double totalEarned = a.getTotalEarnedScore() != null
                                ? a.getTotalEarnedScore()
                                : earnedByAssessment.getOrDefault(a.getId(), 0.0);
                        int compliancePct = totalPossible > 0
                                ? (int) Math.round(totalEarned / totalPossible * 100)
                                : 0;

                        return VendorAssessmentResponse.builder()
                                // id mirrors assessmentId — the generic list
                                // screen navigates on row.id.
                                .id(a.getId())
                                .assessmentId(a.getId())
                                // Flat, and null when unmeasured. compliancePct
                                // above is an int that falls back to 0, which as a
                                // progress bar would read as "0% compliant" for an
                                // assessment nobody has opened.
                                .compliancePercent(totalPossible > 0 ? compliancePct : null)
                                // Resolved from the bulk map above. Null (not 0)
                                // when the assessment has no cycle, so the column
                                // shows a dash rather than a wrong "0".
                                .cycleNo(a.getCycleId() != null ? cycleNoById.get(a.getCycleId()) : null)
                                .vendorId(a.getVendorId())
                                .vendorName(vendor != null ? vendor.getName() : null)
                                .templateName(tName)
                                .status(a.getStatus())
                                .submittedAt(a.getSubmittedAt())
                                .riskRating(a.getRiskRating())
                                .totalEarnedScore(totalEarned)
                                .totalPossibleScore(totalPossible)
                                .openRemediationCount(a.getOpenRemediationCount() != null
                                        ? a.getOpenRemediationCount().intValue() : 0)
                                .progress(Map.of(
                                        "totalQuestions",    total,
                                        "answered",          answered,
                                        "percentComplete",   pct,
                                        "compliancePct",     compliancePct,
                                        "totalEarnedScore",  totalEarned,
                                        "totalPossibleScore", totalPossible))
                                .build();
                    }).toList();
                })));
    }

    /**
     * Cancel a VendorAssessment and close its parent cycle.
     *
     * PATCH /v1/assessments/{assessmentId}/cancel
     *
     * WHY THIS EXISTS:
     *   When a WorkflowInstance is cancelled and restarted (Cancel & Restart from
     *   the admin Workflow Instances page), the old VendorAssessment and its
     *   VendorAssessmentCycle are not automatically updated. They still carry their
     *   original ASSIGNED/ACTIVE statuses and appear in the list alongside the fresh
     *   instance — confusing users and blocking the new cycle from being ACTIVE.
     *
     *   This endpoint marks the stale assessment CANCELLED and closes its cycle.
     *   No data is deleted — the AssessmentTemplateInstance snapshot, SectionInstances,
     *   QuestionInstances, and Responses are all preserved for audit.
     *
     *   Once CANCELLED, the assessment is excluded from the default list view
     *   (listAssessments filters out CANCELLED unless explicitly requested).
     *
     * FLOW (called by useCancelAndRestart in WorkflowPage.jsx):
     *   1. PATCH /v1/workflow-instances/:id/cancel      → WorkflowInstance = CANCELLED
     *   2. PATCH /v1/assessments/:assessmentId/cancel   ← THIS endpoint
     *      → VendorAssessment = CANCELLED
     *      → VendorAssessmentCycle = CLOSED
     *   3. POST  /v1/workflow-instances                 → fresh instance started
     *
     * GUARD: only ASSIGNED / IN_PROGRESS assessments can be cancelled.
     *   SUBMITTED / COMPLETED / REJECTED / CANCELLED are terminal — rejected.
     */
    @PatchMapping("/v1/assessments/{assessmentId}/cancel")
    @Transactional
    @Operation(summary = "Cancel a stale assessment and close its cycle — used during Cancel & Restart")
    public ResponseEntity<ApiResponse<Map<String, Object>>> cancelAssessment(
            @PathVariable Long assessmentId,
            @RequestParam(required = false) String remarks) {

        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        Long userId   = utilityService.getLoggedInDataContext().getId();

        VendorAssessment assessment = assessmentRepository.findByIdAndTenantId(assessmentId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("VendorAssessment", assessmentId));

        // Reject if already in a terminal status — don't touch completed work
        if (List.of("SUBMITTED", "COMPLETED", "REJECTED", "CANCELLED")
                .contains(assessment.getStatus())) {
            throw new BusinessException("ASSESSMENT_ALREADY_TERMINAL",
                    "Assessment is already in terminal status: " + assessment.getStatus(),
                    HttpStatus.CONFLICT);
        }

        String previousStatus = assessment.getStatus();
        assessment.setStatus("CANCELLED");
        assessmentRepository.save(assessment);

        // Close the parent cycle so a new one can become ACTIVE on restart
        VendorAssessmentCycle cycle = cycleRepository.findById(assessment.getCycleId()).orElse(null);
        String previousCycleStatus = null;
        if (cycle != null && "ACTIVE".equals(cycle.getStatus())) {
            previousCycleStatus = cycle.getStatus();
            cycle.setStatus("CLOSED");
            cycleRepository.save(cycle);
            log.info("[ASSESSMENT] Cycle closed | cycleId={} | vendorId={} | cycleNo={}",
                    cycle.getId(), cycle.getVendorId(), cycle.getCycleNo());
        }

        log.info("[ASSESSMENT] Cancelled | assessmentId={} | previousStatus='{}' | cycleStatus='{}' | userId={}",
                assessmentId, previousStatus, previousCycleStatus, userId);

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "assessmentId",   assessmentId,
                "status",         "CANCELLED",
                "previousStatus", previousStatus,
                "cycleId",        assessment.getCycleId(),
                "cycleStatus",    cycle != null ? cycle.getStatus() : "NOT_FOUND",
                "remarks",        remarks != null ? remarks : "Cancelled via admin restart"
        )));
    }

    // ── 10.3 Act on Task (logic unchanged) ────────────────────────────────────

    @PostMapping("/v1/workflows/tasks/{taskId}/act")
    @Transactional
    @Operation(summary = "APPROVE, REJECT, SEND_BACK, or any other action on a workflow task")
    public ResponseEntity<ApiResponse<Map<String, Object>>> actOnTask(
            @PathVariable Long taskId,
            @Valid @RequestBody TaskActionRequest req) {

        Long userId = utilityService.getLoggedInDataContext().getId();
        req.setTaskInstanceId(taskId);
        WorkflowInstanceResponse wfResponse = workflowEngineService.performAction(req, userId);

        TaskInstance task = taskInstanceRepository.findById(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("TaskInstance", taskId));
        StepInstance stepInst = stepInstanceRepository.findById(task.getStepInstanceId()).orElse(null);

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "taskId",         taskId,
                "actionType",     req.getActionType().name(),
                "taskStatus",     task.getStatus().name(),
                "stepStatus",     stepInst != null ? stepInst.getStatus().name() : "",
                "instanceStatus", wfResponse.getStatus().name(),
                "processedAt",    LocalDateTime.now())));
    }

    // ── 10.6 Workflow Instance Status (logic unchanged) ───────────────────────

    @GetMapping("/v1/workflows/instances/{instanceId}/status")
    @Operation(summary = "Get current status and step history of a workflow instance")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getInstanceStatus(
            @PathVariable Long instanceId) {

        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        WorkflowInstance instance = workflowInstanceRepository.findById(instanceId)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowInstance", instanceId));
        if (!tenantId.equals(instance.getTenantId()))
            throw new BusinessException("ACCESS_DENIED", "Access denied",
                    HttpStatus.FORBIDDEN);

        // Gap 6: currentStep resolved from StepInstance snapshot below — no live blueprint read
        // use step count only from blueprint (cheap), snapshot fields for per-step data
        long totalSteps = stepRepository.findByWorkflowIdOrderByStepOrderAsc(instance.getWorkflowId()).size();
        List<StepInstance> history  = stepInstanceRepository.findByWorkflowInstanceIdOrderByCreatedAtAsc(instanceId);
        long completed = history.stream().filter(s -> s.getStatus() == StepStatus.APPROVED).count();
        int  progress  = totalSteps > 0 ? (int) (completed * 100 / totalSteps) : 0;

        // Snapshot reads only — no live blueprint read per step row
        List<Map<String, Object>> stepHistory = history.stream().map(s -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("stepInstanceId", s.getId());
            entry.put("stepName",       s.getSnapName() != null ? s.getSnapName() : "");
            entry.put("stepOrder",      s.getSnapStepOrder() != null ? s.getSnapStepOrder() : 0);
            entry.put("status",         s.getStatus().name());
            entry.put("iterationCount", s.getIterationCount());
            entry.put("startedAt",      s.getStartedAt() != null ? s.getStartedAt().toString() : "");
            return entry;
        }).toList();

        // currentStep from StepInstance snapshot — no blueprint lookup
        StepInstance currentSI = instance.getCurrentStepId() != null
                ? stepInstanceRepository.findById(instance.getCurrentStepId()).orElse(null) : null;

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "workflowInstanceId", instanceId,
                "status",             instance.getStatus().name(),
                "progressPercent",    progress,
                "priority",           instance.getPriority(),
                "currentStep",        currentSI != null ? Map.of(
                        "stepId",    (Object) currentSI.getStepId(),
                        "name",      currentSI.getSnapName() != null ? currentSI.getSnapName() : "",
                        "stepOrder", currentSI.getSnapStepOrder() != null ? currentSI.getSnapStepOrder() : 0) : Map.of(),
                "stepHistory",        stepHistory)));
    }

    // ── 12.1 My Tasks ─────────────────────────────────────────────────────────
    //
    // CHANGED: Delegates to workflowEngineService.getPendingTasksForUser() /
    // getAllTasksForUser() which return enriched TaskInstanceResponse objects
    // with stepName, entityType, entityId, priority, and workflowName.
    //
    // WHY: The frontend TaskInbox calls this endpoint (GET /v1/workflows/my-tasks)
    // via useMyTasks hook. Previously this built a Map manually with only
    // taskId, stepInstanceId, stepName, status, assignedAt, entityType, entityId.
    // It was missing priority and workflowName. The enriched service mapper
    // provides all fields consistently from a single place.
    //
    // The pagination wrapper (dbRepository.findAll) is replaced with a direct
    // service call + manual pagination for the PENDING case. The status filter
    // still works: null → PENDING (default), or any TaskStatus name.

    @GetMapping("/v1/workflows/my-tasks")
    @Operation(summary = "Get all pending tasks for the current user — enriched with step, entity, and workflow context")
    public ResponseEntity<ApiResponse<List<TaskInstanceResponse>>> getMyTasks(
            @RequestParam(required = false) String status,
            @RequestParam(required = false, defaultValue = "TENANT") String scope) {

        var ctx = utilityService.getLoggedInDataContext();
        Long userId = ctx.getId();
        Long activeTenantId = ctx.getTenantId();
        log.info("[MY-TASKS] userId={} status={} scope={} tenantId={}",
                userId, status, scope, activeTenantId);

        List<TaskInstanceResponse> tasks;

        if (status != null && !status.isBlank() && !status.equalsIgnoreCase("ALL")) {
            // Specific status requested — load all and filter
            TaskStatus requestedStatus;
            try {
                requestedStatus = TaskStatus.valueOf(status.toUpperCase());
            } catch (IllegalArgumentException e) {
                throw new BusinessException("INVALID_STATUS",
                        "Unknown task status: " + status + ". Valid values: ALL, " +
                                Arrays.toString(TaskStatus.values()));
            }
            // ── ACTIVE STATUSES USE THE FAST PATH ────────────────────────────
            // getAllTasksForUser() loads EVERY task this user has ever held and
            // fully enriches each one — step, workflow instance, workflow, artifact
            // id, entity title — before this filter throws most of them away.
            // Measured: 410 tasks loaded and enriched, 38-40s, to return 135.
            //
            // getPendingTasksForUser() asks the DB for the active statuses only and
            // restricts to live workflow instances, so it touches a fraction of the
            // rows. It covers exactly PENDING / IN_PROGRESS / DELEGATED, which is
            // what the inbox actually requests. Terminal statuses (APPROVED,
            // EXPIRED, …) are history views and still take the full path.
            boolean isActiveStatus = requestedStatus == TaskStatus.PENDING
                    || requestedStatus == TaskStatus.IN_PROGRESS
                    || requestedStatus == TaskStatus.DELEGATED;

            tasks = (isActiveStatus
                    ? workflowEngineService.getPendingTasksForUser(userId)
                    : workflowEngineService.getAllTasksForUser(userId))
                    .stream()
                    .filter(t -> t.getStatus() == requestedStatus)
                    .toList();
        } else if (status != null && status.equalsIgnoreCase("ALL")) {
            // ALL = return every task regardless of status (full history view)
            tasks = workflowEngineService.getAllTasksForUser(userId);
        } else {
            // Default (no status param): return only active tasks for the inbox
            tasks = workflowEngineService.getPendingTasksForUser(userId);
        }

        // ── Tenant scope ──────────────────────────────────────────────────
        // TaskInstance carries no tenant and the query is by assigned user, so
        // this endpoint has always returned every tenant's tasks together. That
        // was invisible while one identity meant one tenant. Now an external
        // auditor staffed at three clients gets all three interleaved with the
        // firm's own work, and no way to tell which is which.
        //
        // Default TENANT: inside a client you want that client's work, and it
        // restores the behaviour every existing caller assumed.
        // scope=ALL is the cross-client inbox — a deliberate ask, and the one
        // thing a single-tenant GRC tool cannot offer an audit firm at all.
        int beforeScope = tasks.size();
        if (!"ALL".equalsIgnoreCase(scope) && activeTenantId != null) {
            tasks = tasks.stream()
                    // Null tenantId means the workflow instance could not be
                    // resolved; keep it rather than hide it, or a broken task
                    // becomes an invisible one.
                    .filter(t -> t.getTenantId() == null
                            || activeTenantId.equals(t.getTenantId()))
                    .toList();
        }

        log.info("[MY-TASKS] Returning {} tasks (of {} before scope) | userId={} status={} scope={}",
                tasks.size(), beforeScope, userId, status != null ? status : "PENDING", scope);
        return ResponseEntity.ok(ApiResponse.success(tasks));
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    /**
     * Builds the full section → question → option → response tree for an assessment.
     * Works entirely from AssessmentTemplateInstance and AssessmentSectionInstance
     * (instance tables only — never touches the original library tables directly).
     * Logic unchanged.
     */
    /**
     * Fires the compound task gate when every section owned by this responder is
     * submitted. Extracted so the ALREADY_SUBMITTED path can call it too — see the
     * comment there for why that matters after an admin task reset.
     *
     * @return true when the gate was fired
     */
    private boolean fireSectionGateIfAllSubmitted(Long assessmentId,
                                                  AssessmentSectionInstance section,
                                                  Long userId, Long taskId) {
        if (taskId == null) return false;
        AssessmentTemplateInstance ti = templateInstanceRepository
                .findByAssessmentId(assessmentId).orElse(null);
        if (ti == null) return false;

        List<AssessmentSectionInstance> mySections =
                sectionInstanceRepository
                        .findByTemplateInstanceIdAndAssignedUserIdOrderBySectionOrderNo(
                                ti.getId(), section.getAssignedUserId() != null
                                        ? section.getAssignedUserId() : userId);
        boolean allSubmitted = !mySections.isEmpty() &&
                mySections.stream().allMatch(s -> s.getSubmittedAt() != null);

        if (allSubmitted) {
            sectionCompletionService.markAllSectionsCompleteForTask(taskId, userId);
            log.info("[SECTION-SUBMIT] All sections submitted — task gate fired | taskId={}", taskId);
        }
        return allSubmitted;
    }

    /**
     * Shared ObjectMapper. Previously a `new ObjectMapper()` was constructed inside
     * the per-question lambda — one full mapper build per answered multi-choice
     * question. ObjectMapper is thread-safe once configured; constructing it is not
     * cheap and it was pure waste on every read.
     */
    private static final com.fasterxml.jackson.databind.ObjectMapper SECTION_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * Builds the full section/question/answer tree for an assessment.
     *
     * PERFORMANCE — this method feeds the two heaviest reads in the module
     * (GET /v1/assessments/{id} and GET /v1/assessments/{id}/review), so its query
     * count dominates page load.
     *
     * It previously walked the tree issuing one query per node:
     *
     *   per section   → questions
     *   per question  → latest response
     *   per question  → options
     *   per answer    → comments
     *   per FILE_UPLOAD question → attachment count
     *
     * ≈ 3 + S + 3Q round trips. At 10 sections / 90 questions that is ~285 queries;
     * against a remote managed MySQL each one costs a full network round trip, so
     * the endpoint spent almost all its wall time waiting on the wire.
     *
     * Now: a fixed 8 queries regardless of assessment size. Every child collection
     * is fetched in one IN-clause query and grouped in memory. All the bulk finders
     * used here already existed on the repositories.
     */
    private List<SectionInstanceResponse> buildSectionInstances(Long assessmentId) {
        AssessmentTemplateInstance ti = templateInstanceRepository
                .findByAssessmentId(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "TemplateInstance for assessment", assessmentId));

        // ── Q1: sections ─────────────────────────────────────────────────────
        List<AssessmentSectionInstance> sectionInstances = sectionInstanceRepository
                .findByTemplateInstanceIdOrderBySectionOrderNo(ti.getId());
        if (sectionInstances.isEmpty()) return List.of();

        List<Long> sectionIds = sectionInstances.stream()
                .map(AssessmentSectionInstance::getId).toList();

        // ── Q2: every question across every section, one IN query ────────────
        List<AssessmentQuestionInstance> allQuestions =
                questionInstanceRepository.findBySectionInstanceIdInOrderByOrderNo(sectionIds);
        Map<Long, List<AssessmentQuestionInstance>> questionsBySection = allQuestions.stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        AssessmentQuestionInstance::getSectionInstanceId,
                        LinkedHashMap::new, java.util.stream.Collectors.toList()));

        List<Long> questionIds = allQuestions.stream()
                .map(AssessmentQuestionInstance::getId).toList();

        // ── Q3: every option across every question ───────────────────────────
        Map<Long, List<OptionInstanceResponse>> optionsByQuestion = questionIds.isEmpty()
                ? Map.of()
                : optionInstanceRepository.findByQuestionInstanceIdInOrderByOrderNo(questionIds)
                  .stream()
                  .collect(java.util.stream.Collectors.groupingBy(
                          AssessmentOptionInstance::getQuestionInstanceId,
                          LinkedHashMap::new,
                          java.util.stream.Collectors.mapping(
                                  o -> OptionInstanceResponse.builder()
                                       .optionInstanceId(o.getId())
                                       .optionValue(o.getOptionValue())
                                       .score(o.getScore())
                                       .build(),
                                  java.util.stream.Collectors.toList())));

        // ── Q4: every response for the assessment ────────────────────────────
        // Keep the highest id per question — same row findFirst...OrderByIdDesc
        // returned, without one query per question.
        Map<Long, AssessmentResponse> latestResponseByQuestion = new HashMap<>();
        for (AssessmentResponse r : responseRepository.findByAssessmentId(assessmentId)) {
            latestResponseByQuestion.merge(r.getQuestionInstanceId(), r,
                    (a, b) -> a.getId() >= b.getId() ? a : b);
        }

        // ── Q5: comments for exactly those responses ─────────────────────────
        List<Long> responseIds = latestResponseByQuestion.values().stream()
                .map(AssessmentResponse::getId).toList();
        Map<Long, List<CommentResponse>> commentsByResponse = responseIds.isEmpty()
                ? Map.of()
                : commentRepository.findByResponseIdIn(responseIds).stream()
                  .sorted(Comparator.comparing(
                          c -> c.getCreatedAt(),
                          Comparator.nullsLast(Comparator.naturalOrder())))
                  .collect(java.util.stream.Collectors.groupingBy(
                          c -> c.getResponseId(),
                          LinkedHashMap::new,
                          java.util.stream.Collectors.mapping(
                                  c -> CommentResponse.builder()
                                       .commentId(c.getId())
                                       .commentText(c.getCommentText())
                                       .commentedBy(c.getCommentedBy())
                                       .createdAt(c.getCreatedAt())
                                       .build(),
                                  java.util.stream.Collectors.toList())));

        // ── Q6: attachment counts for unanswered FILE_UPLOAD questions ───────
        // FILE_UPLOAD writes no response row — the document IS the answer — so a
        // sentinel response is synthesised to make the question count as answered.
        // Widened beyond FILE_UPLOAD. The counts feed two readers now: whether a
        // FILE_UPLOAD question is answered (its documents ARE the answer), and
        // whether a requires_evidence question of ANY type has had its
        // requirement met. Counting only FILE_UPLOAD left the second reader
        // permanently at zero, so a TEXT question marked requires_evidence
        // stayed amber however many files were attached to it.
        List<Long> fileQiIds = allQuestions.stream()
                .filter(q -> "FILE_UPLOAD".equals(q.getResponseType()) || q.isRequiresEvidence())
                .map(AssessmentQuestionInstance::getId)
                .toList();
        Map<Long, Long> fileAttachCounts = new HashMap<>();
        if (!fileQiIds.isEmpty()) {
            documentLinkRepository.countActiveAttachmentsBulk("QUESTION_RESPONSE", fileQiIds)
                    .forEach(row -> fileAttachCounts.put((Long) row[0], (Long) row[1]));
        }

        // ── Q7: display names for every user referenced by a section ─────────
        Set<Long> sectionUserIds = new HashSet<>();
        sectionInstances.forEach(s -> {
            if (s.getAssignedUserId()         != null) sectionUserIds.add(s.getAssignedUserId());
            if (s.getReviewerAssignedUserId() != null) sectionUserIds.add(s.getReviewerAssignedUserId());
            if (s.getSubmittedBy()            != null) sectionUserIds.add(s.getSubmittedBy());
        });
        // Question-level assignees too: the Review tab's per-question reviewer
        // picker and the contributor label read them off this payload, and
        // without them every picker showed "Reviewer…" over an assigned question.
        allQuestions.forEach(q -> {
            if (q.getAssignedUserId()         != null) sectionUserIds.add(q.getAssignedUserId());
            if (q.getReviewerAssignedUserId() != null) sectionUserIds.add(q.getReviewerAssignedUserId());
        });
        // Collectors.toMap yields a HashMap — get(null) is safe, unlike Map.of().
        Map<Long, String> sectionNameMap = userRepository.findAllById(sectionUserIds).stream()
                .collect(java.util.stream.Collectors.toMap(
                        User::getId,
                        u -> {
                            String fn = u.getFirstName() != null ? u.getFirstName() : "";
                            String ln = u.getLastName()  != null ? u.getLastName()  : "";
                            String full = (fn + " " + ln).trim();
                            return full.isEmpty() ? u.getEmail() : full;
                        }));

        // ── Assemble entirely from memory — no further DB access below ───────
        return sectionInstances.stream().map(si -> {
            List<QuestionInstanceResponse> questions =
                    questionsBySection.getOrDefault(si.getId(), List.of())
                            .stream().map(qi -> {
                                AssessmentResponse r = latestResponseByQuestion.get(qi.getId());

                                AnswerResponse answer = null;
                                if (r != null) {
                                    // Multi-choice is stored as a JSON array in
                                    // responseText, e.g. "[4257,4259]" — expand it so
                                    // org-side views show every selected option, not
                                    // just the last-toggled one.
                                    List<Long> multiIds = new ArrayList<>();
                                    String rt = r.getResponseText();
                                    if (rt != null && rt.startsWith("[")) {
                                        try {
                                            Long[] arr = SECTION_JSON.readValue(rt, Long[].class);
                                            Collections.addAll(multiIds, arr);
                                        } catch (Exception ignored) {}
                                    }
                                    answer = AnswerResponse.builder()
                                            .responseId(r.getId())
                                            .responseText(r.getResponseText())
                                            .selectedOptionInstanceId(r.getSelectedOptionInstanceId())
                                            .selectedOptionInstanceIds(multiIds.isEmpty() ? null : multiIds)
                                            .scoreEarned(r.getScoreEarned())
                                            .reviewerStatus(r.getReviewerStatus())
                                            .submittedAt(r.getSubmittedAt())
                                            .comments(commentsByResponse.getOrDefault(r.getId(), List.of()))
                                            .build();
                                } else if ("FILE_UPLOAD".equals(qi.getResponseType())) {
                                    long docCount = fileAttachCounts.getOrDefault(qi.getId(), 0L);
                                    if (docCount > 0) {
                                        answer = AnswerResponse.builder()
                                                .responseText("[FILE_UPLOADED:" + docCount + "]")
                                                .build();
                                    }
                                }

                                return QuestionInstanceResponse.builder()
                                        .questionInstanceId(qi.getId())
                                        .questionText(qi.getQuestionTextSnapshot())
                                        .responseType(qi.getResponseType())
                                        .weight(qi.getWeight())
                                        .mandatory(qi.isMandatory())
                                        .orderNo(qi.getOrderNo())
                                        // KashiGuard tag, straight off the snapshot column.
                                        .questionTag(qi.getQuestionTagSnapshot())
                                        .requiresEvidence(qi.isRequiresEvidence())
                                        .evidenceCount(fileAttachCounts.getOrDefault(qi.getId(), 0L).intValue())
                                        .assignedUserId(qi.getAssignedUserId())
                                        .assignedUserName(sectionNameMap.get(qi.getAssignedUserId()))
                                        .reviewerAssignedUserId(qi.getReviewerAssignedUserId())
                                        .reviewerAssignedUserName(sectionNameMap.get(qi.getReviewerAssignedUserId()))
                                        .options(optionsByQuestion.getOrDefault(qi.getId(), List.of()))
                                        .currentResponse(answer)
                                        .build();
                            }).toList();

            return SectionInstanceResponse.builder()
                    .sectionInstanceId(si.getId())
                    .sectionName(si.getSectionNameSnapshot())
                    .sectionOrderNo(si.getSectionOrderNo())
                    .assignedUserId(si.getAssignedUserId())
                    .assignedUserName(sectionNameMap.get(si.getAssignedUserId()))
                    .reviewerAssignedUserId(si.getReviewerAssignedUserId())
                    .reviewerAssignedUserName(sectionNameMap.get(si.getReviewerAssignedUserId()))
                    .submittedAt(si.getSubmittedAt())
                    .submittedBy(si.getSubmittedBy())
                    .submittedByName(sectionNameMap.get(si.getSubmittedBy()))
                    .reopenedAt(si.getReopenedAt())
                    .reviewerSubmittedAt(si.getReviewerSubmittedAt())
                    .reviewerReopenedAt(si.getReviewerReopenedAt())
                    .questions(questions)
                    .build();
        }).toList();
    }


    // ══════════════════════════════════════════════════════════════
    // SECTION COMPLETION ENDPOINTS — fire TaskSectionEvent per section
    // Called from the frontend when a user completes a distinct section
    // of work within a compound task step. Each fires a domain event
    // that TaskSectionCompletionService routes to the correct section.
    // ══════════════════════════════════════════════════════════════

    /** Step 3: CISO confirms all questionnaire sections are assigned */
    @PostMapping("/v1/assessments/{assessmentId}/confirm-assignment")
    @Transactional
    @Operation(summary = "Step 3: fire SECTIONS_ASSIGNED + ASSIGNMENT_CONFIRMED section events")
    public ResponseEntity<ApiResponse<Void>> confirmAssignment(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId) {
        Long userId = utilityService.getLoggedInDataContext().getId();
        loadAssessmentInTenant(assessmentId);
        // Fire SECTIONS_ASSIGNED first — marks the "assign sections" gate complete.
        // This section has requiresAssignment=true in the blueprint but no workflow
        // sub-tasks are created for step 3 (responder tasks come at step 4 via engine fan-out).
        // Firing the event directly here is the correct approach — onSectionEvent is idempotent.
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "SECTIONS_ASSIGNED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        // Fire ASSIGNMENT_CONFIRMED — marks the "confirm all assigned" gate complete.
        // Both required sections now complete → isAllRequiredComplete=true → auto-approve task
        // → workflow advances to step 4 → engine creates tasks for all VENDOR_RESPONDER users.
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "ASSIGNMENT_CONFIRMED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        log.info("[SECTION-EVENT] SECTIONS_ASSIGNED + ASSIGNMENT_CONFIRMED | assessmentId={} | taskId={}",
                assessmentId, taskId);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /**
     * Step 4: Responder submits a section.
     * POST /v1/assessments/:id/sections/:sectionInstanceId/submit
     *
     * - Sets submitted_at on the section instance (locks it for editing)
     * - Clears contributor assignedUserId on all questions in the section
     *   (contributors lose access; responder must re-assign after reopen)
     * - If ALL sections assigned to this responder's task are now submitted,
     *   fires the compound task gate events → task auto-approves
     * - Partial answers allowed — no mandatory-question check
     */
    @PostMapping("/v1/assessments/{assessmentId}/sections/{sectionInstanceId}/submit")
    @Transactional
    @Operation(summary = "Step 4: Responder submits a section (locks it)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submitSection(
            @PathVariable Long assessmentId,
            @PathVariable Long sectionInstanceId,
            @RequestParam(required = false) Long taskId) {

        Long userId = utilityService.getLoggedInDataContext().getId();
        VendorAssessment assessment = loadAssessmentInTenant(assessmentId);

        // ── THIS ENDPOINT HAD NO GUARD OF ANY KIND ──────────────────────────
        //
        // The class javadoc lists assertUserHasActiveTask as being called at the
        // top of getAssessment, submitAnswer and reviewAssessment. It was never
        // added here, so any authenticated user who knew an assessmentId and a
        // sectionInstanceId could lock a section — including one belonging to
        // another vendor's responder.
        //
        // Same guard, same wording as the other three, so this endpoint is no
        // longer the odd one out.
        assertUserHasActiveTask(assessment, userId, "submit section");

        AssessmentSectionInstance section = sectionInstanceRepository.findById(sectionInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("SectionInstance", sectionInstanceId));

        // ── AND WHOSE SECTION IT IS ─────────────────────────────────────────
        //
        // Holding a task on the assessment says you are one of its responders.
        // It does not say which sections are yours, and submitting a section
        // LOCKS it for its real owner — who is then told nothing and has no way
        // to reopen it themselves.
        //
        // An unassigned section is left open deliberately: that is the state
        // before the CISO has allocated anything, and refusing it would mean
        // nobody can submit a section nobody owns.
        //
        // There is no submit-on-behalf path here. If a CISO needs to close
        // somebody else's section they reassign it first, which is an act that
        // leaves a record — a silent submit under another person's name is not.
        if (section.getAssignedUserId() != null && !section.getAssignedUserId().equals(userId)) {
            throw new BusinessException("SECTION_NOT_YOURS",
                    "This section is assigned to someone else. Only its owner can submit it — "
                            + "reassign it first if it needs to move.",
                    HttpStatus.FORBIDDEN);
        }

        if (section.getSubmittedAt() != null) {
            // Already locked — but STILL evaluate the compound gate before returning.
            //
            // An admin task reset clears task_section_items back to 0/N required
            // while leaving submitted_at on the section instances. This early return
            // used to skip the gate check entirely, so re-submitting was a no-op and
            // the re-issued task could never be completed by anyone: FILL steps have
            // no task-level Submit button, and reopening is CISO-only.
            //
            // markAllSectionsCompleteForTask is idempotent, and the condition below
            // is the same one the normal path uses — this only fires when every
            // section owned by this responder really is submitted.
            boolean gateFired = fireSectionGateIfAllSubmitted(assessmentId, section, userId, taskId);
            Map<String, Object> already = new LinkedHashMap<>();
            already.put("sectionInstanceId", sectionInstanceId);
            already.put("status", "ALREADY_SUBMITTED");
            already.put("submittedAt", section.getSubmittedAt().toString());
            already.put("gateFired", gateFired);
            return ResponseEntity.ok(ApiResponse.success(already));
        }

        // ── EVIDENCE GATE ────────────────────────────────────────────────
        //
        // A question carrying requires_evidence must have at least one document
        // linked to it before the section can be locked. Checked HERE, before
        // the lock, because a submitted section is read-only — finding out
        // afterwards would mean a CISO reopen for a missing PDF.
        //
        // Costs one query regardless of section size: every question instance
        // in the section is already being loaded below, so the ids are free,
        // and document_links answers for all of them at once.
        //
        // No existing question is affected. requires_evidence defaults to false
        // on every row, so this gate is inert until somebody deliberately marks
        // a question in the library.
        List<AssessmentQuestionInstance> sectionQuestions =
                questionInstanceRepository.findBySectionInstanceIdOrderByOrderNo(sectionInstanceId);

        List<Long> needEvidence = sectionQuestions.stream()
                .filter(AssessmentQuestionInstance::isRequiresEvidence)
                .map(AssessmentQuestionInstance::getId)
                .toList();

        if (!needEvidence.isEmpty()) {
            Set<Long> haveEvidence = documentLinkRepository
                    .findByEntityTypeAndEntityIdIn("QUESTION_RESPONSE", needEvidence)
                    .stream()
                    .map(com.kashi.grc.document.domain.DocumentLink::getEntityId)
                    .collect(java.util.stream.Collectors.toSet());

            List<AssessmentQuestionInstance> missing = sectionQuestions.stream()
                    .filter(AssessmentQuestionInstance::isRequiresEvidence)
                    .filter(q -> !haveEvidence.contains(q.getId()))
                    .toList();

            if (!missing.isEmpty()) {
                // Name them. "Evidence missing" on a forty-question section is
                // a scavenger hunt; the question numbers are what the person
                // needs to go and fix it.
                String which = missing.stream()
                        .map(q -> "Q" + (q.getOrderNo() != null ? q.getOrderNo() : q.getId()))
                        .collect(java.util.stream.Collectors.joining(", "));
                log.info("[SECTION-SUBMIT] Blocked on evidence | sectionInstanceId={} | missing={}",
                        sectionInstanceId, which);
                throw new BusinessException("EVIDENCE_REQUIRED",
                        missing.size() == 1
                                ? "This section cannot be submitted yet: " + which
                                  + " requires an attached document."
                                : "This section cannot be submitted yet: " + which
                                  + " require an attached document.",
                        HttpStatus.BAD_REQUEST);
            }
        }

        // Lock the section
        section.setSubmittedAt(LocalDateTime.now());
        section.setSubmittedBy(userId);
        sectionInstanceRepository.save(section);

        // NOTE: assignedUserId is intentionally NOT cleared on submit.
        // It is preserved for audit (who was assigned to each question).
        // Access control is handled by section.submittedAt being non-null.
        // On reopen, the responder must explicitly re-assign contributors.
        // Was a second findBySectionInstanceId here; the gate above already
        // loaded the same rows. Kept under the original name so nothing below
        // has to change.
        List<AssessmentQuestionInstance> questions = sectionQuestions;

        log.info("[SECTION-SUBMIT] Section locked | sectionInstanceId={} | assessmentId={} | userId={}",
                sectionInstanceId, assessmentId, userId);

        // Contributor tracking is via CONTRIBUTOR_ASSIGNMENT ActionItems (created in doAssignQuestion).
        // No contributor TaskInstances exist — the sub-task close/reject block was removed.

        // Check if ALL sections assigned to this responder are now submitted
        // If so, fire the compound task gate → task auto-approves
        fireSectionGateIfAllSubmitted(assessmentId, section, userId, taskId);

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "sectionInstanceId", sectionInstanceId,
                "status", "SUBMITTED",
                "submittedAt", section.getSubmittedAt().toString())));
    }

    /**
     * Step 4: CISO/VRM/ORG_ADMIN reopens a submitted section.
     * POST /v1/assessments/:id/sections/:sectionInstanceId/reopen
     *
     * - Clears submitted_at (unlocks section for editing)
     * - Does NOT restore contributor assignments (responder must re-assign)
     * - Contributor answers are preserved (only access is revoked)
     */
    @PostMapping("/v1/assessments/{assessmentId}/sections/{sectionInstanceId}/reopen")
    @Transactional
    @Operation(summary = "CISO/VRM/ORG_ADMIN reopens a submitted section")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reopenSection(
            @PathVariable Long assessmentId,
            @PathVariable Long sectionInstanceId) {

        Long userId = utilityService.getLoggedInDataContext().getId();
        User currentUser = utilityService.getLoggedInDataContext();

        // ── PERMISSION FIRST, ROLE NAMES ONLY AS A FALLBACK ──────────────
        //
        // This read `"VENDOR_CISO".equals(name) || "VENDOR_VRM".equals(name)`
        // and nothing else, which is a role name compiled into a controller:
        // rename the role, add a third vendor role that legitimately needs to
        // reopen, or stand up a tenant that calls its CISO something else, and
        // the capability disappears with no error to follow.
        //
        // assessment.section.reopen is the permission that means this, it is
        // already seeded (sql/65), and the vendor tab already gates its Reopen
        // button on it. The server was the half that had not caught up — so the
        // button was permission-driven and the endpoint behind it was not.
        //
        // The role check is KEPT as a fallback rather than deleted. If the
        // permission has not reached a tenant's roles yet, removing the names
        // outright would take the capability away from the two roles that have
        // always had it, mid-assessment. The fallback costs nothing and can be
        // dropped once every tenant's roles carry the grant.
        //
        // Org-side users are still excluded either way: they should raise a
        // Revision Request rather than take unilateral access to the vendor's
        // submission, and the permission is not granted to org roles.
        boolean hasReopenPermission = currentUser.getRoles().stream()
                .filter(r -> r.getPermissions() != null)
                .flatMap(r -> r.getPermissions().stream())
                .anyMatch(p -> "assessment.section.reopen".equals(p.getCode()));

        boolean hasLegacyRole = currentUser.getRoles().stream().anyMatch(r -> {
            String name = r.getName() != null ? r.getName() : "";
            return "VENDOR_CISO".equals(name) || "VENDOR_VRM".equals(name);
        });

        boolean canReopen = hasReopenPermission || hasLegacyRole;

        if (!canReopen) {
            throw new BusinessException("ACCESS_DENIED",
                    "Reopening a submitted section needs the "
                            + "assessment.section.reopen permission.",
                    HttpStatus.FORBIDDEN);
        }

        loadAssessmentInTenant(assessmentId);

        AssessmentSectionInstance section = sectionInstanceRepository.findById(sectionInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("SectionInstance", sectionInstanceId));

        if (section.getSubmittedAt() == null) {
            return ResponseEntity.ok(ApiResponse.success(Map.of(
                    "sectionInstanceId", sectionInstanceId,
                    "status", "NOT_SUBMITTED")));
        }

        // Unlock — clear submitted state
        section.setSubmittedAt(null);
        section.setSubmittedBy(null);
        section.setReopenedAt(LocalDateTime.now());
        section.setReopenedBy(userId);
        sectionInstanceRepository.save(section);

        log.info("[SECTION-REOPEN] Section reopened | sectionInstanceId={} | assessmentId={} | by={}",
                sectionInstanceId, assessmentId, userId);

        // Revert the responder's FILL-step task from APPROVED back to IN_PROGRESS
        // so they can access the fill page again through their task inbox.
        // Without this, their task stays APPROVED and they have no way to navigate
        // back to the fill page from their inbox.
        if (section.getAssignedUserId() != null) {
            try {
                VendorAssessment assessment = assessmentRepository.findById(assessmentId).orElse(null);
                if (assessment != null && assessment.getCycleId() != null) {
                    cycleRepository.findById(assessment.getCycleId()).ifPresent(cycle -> {
                        if (cycle.getWorkflowInstanceId() != null) {
                            stepInstanceRepository.findByWorkflowInstanceIdOrderByCreatedAtAsc(
                                            cycle.getWorkflowInstanceId())
                                    .stream()
                                    .filter(si -> si.getSnapStepAction() == StepAction.FILL)
                                    .findFirst()
                                    .ifPresent(fillStep -> {
                                        taskInstanceRepository.findByStepInstanceId(fillStep.getId())
                                                .stream()
                                                .filter(t -> section.getAssignedUserId().equals(t.getAssignedUserId())
                                                        && t.getTaskRole() == com.kashi.grc.workflow.enums.TaskRole.ACTOR
                                                        && t.getStatus() == TaskStatus.APPROVED)
                                                .forEach(t -> {
                                                    t.setStatus(TaskStatus.IN_PROGRESS);
                                                    t.setActedAt(null);
                                                    t.setRemarks("Section reopened — responder needs to resubmit");
                                                    taskInstanceRepository.save(t);
                                                    log.info("[SECTION-REOPEN] Responder task reverted to IN_PROGRESS | taskId={} | responderUserId={}",
                                                            t.getId(), section.getAssignedUserId());
                                                });
                                    });
                        }
                    });
                }
            } catch (Exception e) {
                log.warn("[SECTION-REOPEN] Could not revert task status: {}", e.getMessage());
            }
        }

        // Notify the responder and post an activity comment
        if (section.getAssignedUserId() != null && !section.getAssignedUserId().equals(userId)) {
            // Resolve reopener name from userRepository (resolveUserName is in CommentService, not here)
            String reopenerName = userRepository.findById(userId).map(u -> {
                String fn = u.getFirstName() != null ? u.getFirstName() : "";
                String ln = u.getLastName()  != null ? u.getLastName()  : "";
                String full = (fn + " " + ln).trim();
                return full.isEmpty() ? u.getEmail() : full;
            }).orElse("Someone");

            String sectionName = section.getSectionNameSnapshot() != null
                    ? section.getSectionNameSnapshot() : "a section";

            notificationService.send(
                    section.getAssignedUserId(),
                    "SECTION_REOPENED",
                    reopenerName + " has unlocked \"" + sectionName + "\" — please review and resubmit.",
                    "SECTION_INSTANCE", sectionInstanceId
            );

            // Post a VENDOR_INTERNAL system comment on the section's first question
            // so the activity tab shows who unlocked it and when
            questionInstanceRepository.findBySectionInstanceIdOrderByOrderNo(sectionInstanceId)
                    .stream().findFirst().ifPresent(qi -> {
                        try {
                            Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
                            com.kashi.grc.comment.domain.EntityComment note =
                                    com.kashi.grc.comment.domain.EntityComment.builder()
                                            .tenantId(tenantId)
                                            .entityType(com.kashi.grc.comment.domain.EntityComment.EntityType.QUESTION_RESPONSE)
                                            .entityId(qi.getId())
                                            .questionInstanceId(qi.getId())
                                            .createdBy(userId)
                                            .commentText("Section unlocked by " + reopenerName + " — please update your answers and resubmit.")
                                            .commentType(com.kashi.grc.comment.domain.EntityComment.CommentType.SYSTEM)
                                            .visibility(com.kashi.grc.comment.domain.EntityComment.Visibility.VENDOR_INTERNAL)
                                            .build();
                            entityCommentRepository.save(note);
                        } catch (Exception e) {
                            log.warn("[SECTION-REOPEN] Could not post system comment: {}", e.getMessage());
                        }
                    });
        }

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "sectionInstanceId", sectionInstanceId,
                "status", "REOPENED",
                "reopenedAt", section.getReopenedAt().toString())));
    }

    /**
     * POST /v1/assessments/:id/sections/:sectionInstanceId/contributor-submit
     * Contributor submits their answers for a specific section group.
     *
     * - Records submission in contributor_section_submissions
     * - Locks this section's questions as read-only for the contributor
     * - If ALL sections containing this contributor's questions are now submitted
     *   → auto-approves their sub-task (disappears from inbox)
     */
    @PostMapping("/v1/assessments/{assessmentId}/sections/{sectionInstanceId}/contributor-submit")
    @Transactional
    @Operation(summary = "Contributor submits answers for a section group")
    public ResponseEntity<ApiResponse<Map<String, Object>>> contributorSubmitSection(
            @PathVariable Long assessmentId,
            @PathVariable Long sectionInstanceId,
            @RequestParam(required = false) Long taskId) {

        Long userId = utilityService.getLoggedInDataContext().getId();

        // ── THE TASK IS YOURS — CHECKED BEFORE EITHER PATH ──────────────────
        //
        // Hoisted above the ALREADY_SUBMITTED branch below, which it used to
        // sit under. The branch calls approveContributorTaskIfAllSubmitted,
        // which runs countByTaskInstanceId(taskId) — a count that is NOT scoped
        // to the caller — and returns it in the response body. The approve
        // itself was never at risk, because WorkflowEngineService.performAction
        // opens with requireTaskOwnership and throws TASK_NOT_YOURS, but a
        // caller holding any submission row of their own could read a row count
        // for a task belonging to someone else.
        //
        // One check in front of both paths rather than one per path: the same
        // reason the obligation loop became a service.
        //
        // Revision flow: the contributor's task is already APPROVED so taskId
        // is null, and there is nothing to check — access came from the open
        // obligation bypass, not from a task.
        if (taskId != null) {
            TaskInstance task = taskInstanceRepository.findById(taskId)
                    .orElseThrow(() -> new ResourceNotFoundException("TaskInstance", taskId));
            if (!userId.equals(task.getAssignedUserId())) {
                throw new BusinessException("ACCESS_DENIED", "Task does not belong to you.",
                        HttpStatus.FORBIDDEN);
            }
        }

        // ── ALREADY SUBMITTED, BUT STILL DO THE WORK BELOW ──────────────────
        //
        // This used to be a bare `return ALREADY_SUBMITTED`, and that was a
        // dead end for one person in one real sequence:
        //
        //   1. contributor is assigned ONE question in section S, answers it,
        //      locks S — which writes the contributor_section_submissions row
        //   2. the responder later assigns them a SECOND question in S
        //   3. they can answer it (QuestionItemCard's canEdit is
        //      `owedHere || (editable && !settled)` — an open obligation beats
        //      the section lock, mirroring the server's own bypass)
        //   4. they press Lock again — and the row from step 1 is still there,
        //      so this returned here, forty lines above the loop that closes
        //      their CONTRIBUTOR_ASSIGNMENT items
        //
        // The item stayed OPEN forever. Their inbox never cleared, and the
        // sub-task gate was never re-evaluated either.
        //
        // The row is NOT cleared on re-assignment to fix this, deliberately:
        // that would make their earlier answers in S editable again, silently,
        // because a responder added one unrelated question. The lock is a true
        // statement about the work they held when they took it. What was
        // missing is the way out of the NEW obligation, and owedHere already
        // grants exactly the one question they owe.
        //
        // This is the third place the same pattern bit — an early return
        // skipping work that must still happen. submitSection carries a
        // comment about its own version; assistantSubmitSection in
        // ReviewController is the mirror of this one.
        if (contributorSectionSubmissionRepository
                .existsBySectionInstanceIdAndContributorUserId(sectionInstanceId, userId)) {

            int reclosed = obligationService.closeAssignmentObligations(
                    sectionInstanceId, userId,
                    utilityService.getLoggedInDataContext().getTenantId(),
                    AssessmentObligationService.CONTRIBUTOR_ASSIGNMENT,
                    "Answers locked by contributor");

            ContributorGate reGate = approveContributorTaskIfAllSubmitted(assessmentId, userId, taskId);

            log.info("[CONTRIBUTOR-SUBMIT] Re-submit on locked section | si={} | userId={} | " +
                            "obligationsClosed={} | taskApproved={}",
                    sectionInstanceId, userId, reclosed, reGate.approved());

            Map<String, Object> already = new LinkedHashMap<>();
            already.put("status", "ALREADY_SUBMITTED");
            already.put("sectionInstanceId", sectionInstanceId);
            already.put("obligationsClosed", reclosed);
            already.put("submittedSections", reGate.submitted());
            already.put("totalSections", reGate.total());
            already.put("taskApproved", reGate.approved());
            return ResponseEntity.ok(ApiResponse.success(already));
        }

        // Task ownership is checked above, in front of both paths.

        // Record submission
        contributorSectionSubmissionRepository.save(ContributorSectionSubmission.builder()
                .assessmentId(assessmentId)
                .sectionInstanceId(sectionInstanceId)
                .contributorUserId(userId)
                .taskInstanceId(taskId)
                .submittedAt(LocalDateTime.now())
                .build());

        log.info("[CONTRIBUTOR-SUBMIT] Section submitted | sectionInstanceId={} | userId={} | taskId={}",
                sectionInstanceId, userId, taskId);

        // ── CLOSE THIS CONTRIBUTOR'S OBLIGATIONS FOR THIS SECTION ───────────
        //
        // The item is the per-question record of "was this person asked, and
        // are they done"; locking the section is when the second half becomes
        // true.
        //
        // The loop that used to live here is now
        // AssessmentObligationService.closeAssignmentObligations — because the
        // ALREADY_SUBMITTED path above has to run it too, and the reviewer side
        // had a byte-for-byte copy of it with one string different. Its javadoc
        // carries the three scopes and why each one matters; the short version
        // is that a revision request, a clarification or a KashiGuard finding
        // on a question in this section MUST survive the lock, because the open
        // obligation is what lets the contributor back in to answer it.
        //
        // It is also one query now rather than one per question.
        obligationService.closeAssignmentObligations(
                sectionInstanceId, userId,
                utilityService.getLoggedInDataContext().getTenantId(),
                AssessmentObligationService.CONTRIBUTOR_ASSIGNMENT,
                "Answers locked by contributor");

        // Check if ALL sections with this contributor's questions are now submitted.
        // Revision flow (taskId=null): skip task-approval gate — there's no active task
        // to approve. Just record the submission and return.
        if (taskId == null) {
            log.info("[CONTRIBUTOR-SUBMIT] Revision flow — no task to approve | userId={} | si={}",
                    userId, sectionInstanceId);
            return ResponseEntity.ok(ApiResponse.success(Map.of(
                    "status", "SECTION_SUBMITTED",
                    "sectionInstanceId", sectionInstanceId,
                    "submittedSections", 1,
                    "totalSections",     1,
                    "taskApproved",      false)));
        }

        ContributorGate gate = approveContributorTaskIfAllSubmitted(assessmentId, userId, taskId);

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "status",          gate.approved() ? "TASK_APPROVED" : "SECTION_SUBMITTED",
                "sectionInstanceId", sectionInstanceId,
                "submittedSections", gate.submitted(),
                "totalSections",     gate.total(),
                "taskApproved",      gate.approved())));
    }

    /** Result of the contributor sub-task gate — see the method below. */
    private record ContributorGate(long total, long submitted, boolean approved) {}

    /**
     * Approves the contributor's sub-task when every section carrying their
     * questions has been submitted, and reports the counts it used.
     *
     * Extracted because the ALREADY_SUBMITTED path above has to evaluate the
     * same gate: a contributor who was assigned another question after locking
     * a section, answered it and pressed Lock again needs their sub-task
     * reconsidered, not skipped.
     *
     * It returns the counts rather than just the verdict so the response body
     * can report them without running the two COUNTs a second time.
     *
     * Null taskId is the revision flow — the contributor's task is already
     * APPROVED and there is nothing to gate, so this reports zeros and false
     * without touching anything.
     *
     * TASK_TERMINAL is swallowed, as it was inline: an already-approved task is
     * the expected outcome of a second call, not a failure.
     */
    private ContributorGate approveContributorTaskIfAllSubmitted(Long assessmentId, Long userId, Long taskId) {
        if (taskId == null) return new ContributorGate(0, 0, false);

        long totalSections = contributorSectionSubmissionRepository
                .countDistinctSectionsWithAssignments(assessmentId, userId);
        long submittedSections = contributorSectionSubmissionRepository
                .countByTaskInstanceId(taskId);

        boolean allDone = submittedSections >= totalSections && totalSections > 0;
        log.info("[CONTRIBUTOR-SUBMIT] Gate check | userId={} | submitted={} | total={} | allDone={}",
                userId, submittedSections, totalSections, allDone);

        if (allDone) {
            try {
                TaskActionRequest req = new TaskActionRequest();
                req.setTaskInstanceId(taskId);
                req.setActionType(ActionType.APPROVE);
                req.setRemarks("Contributor submitted all assigned section answers");
                workflowEngineService.performAction(req, userId);
                log.info("[CONTRIBUTOR-SUBMIT] Sub-task approved | taskId={}", taskId);
            } catch (BusinessException e) {
                if (!"TASK_TERMINAL".equals(e.getErrorCode())) throw e;
            }
        }
        return new ContributorGate(totalSections, submittedSections, allDone);
    }

    /**
     * POST /v1/assessments/:id/sections/:sectionInstanceId/contributor-reopen
     *
     * Responder sends a section back to its contributor(s).
     *
     * WHY THIS EXISTS:
     *   contributor-submit records a row in contributor_section_submissions and,
     *   once every section is in, auto-approves the contributor's sub-task. After
     *   that the contributor has no task and the section reads as locked, so any
     *   question they left blank was stranded — the responder could not send it
     *   back, and ResponderActions (Accept / Request revision / Override) only
     *   renders when an answer exists, so a blank question had no controls at all.
     *
     * Effects:
     *   - Deletes the submission row(s), unlocking the section for the contributor
     *   - Raises a CONTRIBUTOR_REOPEN action item so it returns to their inbox.
     *     The contributor's task is already APPROVED, so a task cannot carry this —
     *     the action item + openWork bypass is the same route the revision-request
     *     flow uses, and is what makes the fill page reachable again.
     *
     * @param contributorUserId optional — omit to send back to every contributor
     *                          who submitted this section.
     */
    @PostMapping("/v1/assessments/{assessmentId}/sections/{sectionInstanceId}/contributor-reopen")
    @Transactional
    @Operation(summary = "Responder reopens a contributor's submitted section so blanks can be filled")
    public ResponseEntity<ApiResponse<Map<String, Object>>> contributorReopenSection(
            @PathVariable Long assessmentId,
            @PathVariable Long sectionInstanceId,
            @RequestParam(required = false) Long contributorUserId,
            @RequestParam(required = false) String remarks) {

        Long responderId = utilityService.getLoggedInDataContext().getId();
        Long tenantId    = utilityService.getLoggedInDataContext().getTenantId();

        AssessmentSectionInstance si = sectionInstanceRepository.findById(sectionInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("SectionInstance", sectionInstanceId));
        AssessmentTemplateInstance ti = templateInstanceRepository.findByAssessmentId(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("TemplateInstance for assessment", assessmentId));
        if (!si.getTemplateInstanceId().equals(ti.getId()))
            throw new com.kashi.grc.common.exception.ValidationException(
                    "SectionInstance does not belong to assessment " + assessmentId);

        List<ContributorSectionSubmission> submissions = contributorUserId != null
                ? contributorSectionSubmissionRepository
                  .findBySectionInstanceIdAndContributorUserId(sectionInstanceId, contributorUserId)
                  .map(List::of).orElse(List.of())
                : contributorSectionSubmissionRepository.findBySectionInstanceId(sectionInstanceId);

        Set<Long> reopenedFor = new LinkedHashSet<>();
        for (ContributorSectionSubmission sub : submissions) {
            reopenedFor.add(sub.getContributorUserId());
            contributorSectionSubmissionRepository.delete(sub);
        }

        // The responder may also be sending back a section the contributor never
        // formally submitted (task auto-approved by another route). Fall back to
        // whoever holds questions in this section so they still get an inbox entry.
        if (reopenedFor.isEmpty()) {
            if (contributorUserId != null) {
                reopenedFor.add(contributorUserId);
            } else {
                questionInstanceRepository.findBySectionInstanceIdOrderByOrderNo(sectionInstanceId)
                        .stream()
                        .map(AssessmentQuestionInstance::getAssignedUserId)
                        .filter(Objects::nonNull)
                        .forEach(reopenedFor::add);
            }
        }

        String note = (remarks == null || remarks.isBlank())
                ? "Section reopened — please answer the remaining questions."
                : remarks.trim();

        for (Long contribId : reopenedFor) {
            if (contribId.equals(responderId)) continue;   // don't notify yourself

            ActionItem item = ActionItem.builder()
                    .tenantId(tenantId)
                    .createdBy(responderId)
                    .assignedTo(contribId)
                    .sourceType(ActionItem.SourceType.SYSTEM)
                    .sourceId(sectionInstanceId)
                    .entityType(ActionItem.EntityType.QUESTION_RESPONSE)
                    .entityId(sectionInstanceId)
                    .title("Section reopened: " + si.getSectionNameSnapshot())
                    .description(note)
                    .status(ActionItem.Status.OPEN)
                    .priority(ActionItem.Priority.MEDIUM)
                    .remediationType("CONTRIBUTOR_REOPEN")
                    .build();
            actionItemRepository.save(item);

            // openWork=1 — the contributor's task is APPROVED, so access comes from
            // the open-obligation bypass, not from a task.
            item.setNavContext(String.format(
                    "{\"assigneeRoute\":\"/vendor/assessments/%d/fill?openWork=1\"" +
                            ",\"sectionInstanceId\":%d,\"assessmentId\":%d}",
                    assessmentId, sectionInstanceId, assessmentId));
            actionItemRepository.save(item);

            notificationService.send(contribId, "SECTION_REOPENED",
                    "A section was reopened — please answer the remaining questions",
                    "QUESTION_RESPONSE", sectionInstanceId);
        }

        log.info("[CONTRIBUTOR-REOPEN] si={} | cleared={} | notified={} | by={}",
                sectionInstanceId, submissions.size(), reopenedFor.size(), responderId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("sectionInstanceId", sectionInstanceId);
        resp.put("submissionsCleared", submissions.size());
        resp.put("contributorsNotified", reopenedFor.size());
        resp.put("message", "Section reopened for " + reopenedFor.size() + " contributor(s)");
        return ResponseEntity.ok(ApiResponse.success(resp));
    }

    /**
     * GET /v1/assessments/:id/sections/:sectionInstanceId/contributor-status
     * Returns which section groups the contributor has submitted.
     * Used by the fill page to show submitted state per section in contributor mode.
     */
    @GetMapping("/v1/assessments/{assessmentId}/contributor-section-status")
    @Transactional(readOnly = true)
    @Operation(summary = "Contributor: get submission status for each of their sections")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getContributorSectionStatus(
            @PathVariable Long assessmentId,
            // Optional: the lookup below is by assessmentId + logged-in userId and
            // never reads taskId. It was required, which made this endpoint
            // uncallable on a revision entry (contributor's task is APPROVED, so
            // there is no active taskId) — leaving the section stuck showing
            // "Submit answers" after a refresh even once they had re-submitted.
            @RequestParam(required = false) Long taskId) {

        Long userId = utilityService.getLoggedInDataContext().getId();

        List<Map<String, Object>> result =
                contributorSectionSubmissionRepository
                        .findByAssessmentIdAndContributorUserId(assessmentId, userId)
                        .stream()
                        .map(s -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("sectionInstanceId", s.getSectionInstanceId());
                            m.put("submittedAt", s.getSubmittedAt().toString());
                            return m;
                        })
                        .toList();

        return ResponseEntity.ok(ApiResponse.success(result));
    }

    /**
     * GET /v1/assessments/:id/sections/status
     * Returns all section instances with assignment + submission status.
     * Used by CISO/VRM/ORG_ADMIN for the management overview (VendorDetailPage tab)
     * and FillPage observer reopen buttons.
     */
    @GetMapping("/v1/assessments/{assessmentId}/sections/status")
    @Transactional(readOnly = true)
    @Operation(summary = "CISO/VRM/ORG_ADMIN: all sections with assignment and submission status")
    public ResponseEntity<ApiResponse<List<SectionInstanceResponse>>> getSectionsStatus(
            @PathVariable Long assessmentId) {

        Long userId = utilityService.getLoggedInDataContext().getId();
        User currentUser = utilityService.getLoggedInDataContext();

        boolean canView = currentUser.getRoles().stream().anyMatch(r ->
                r.getSide() == com.kashi.grc.usermanagement.domain.RoleSide.ORGANIZATION
                        || "VENDOR_CISO".equals(r.getName())
                        || "VENDOR_VRM".equals(r.getName())
                        || r.getSide() == com.kashi.grc.usermanagement.domain.RoleSide.SYSTEM);

        if (!canView) {
            throw new BusinessException("ACCESS_DENIED",
                    "Only CISO, VRM or Org Admin can view section status.",
                    HttpStatus.FORBIDDEN);
        }

        AssessmentTemplateInstance ti = templateInstanceRepository
                .findByAssessmentId(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("TemplateInstance for assessment", assessmentId));

        // Bulk-load user names for all assigned + submitted users
        List<AssessmentSectionInstance> sections =
                sectionInstanceRepository.findByTemplateInstanceIdOrderBySectionOrderNo(ti.getId());

        Set<Long> userIds = new HashSet<>();
        sections.forEach(s -> {
            if (s.getAssignedUserId() != null) userIds.add(s.getAssignedUserId());
            if (s.getSubmittedBy()    != null) userIds.add(s.getSubmittedBy());
            if (s.getReopenedBy()     != null) userIds.add(s.getReopenedBy());
        });
        Map<Long, String> nameMap = userRepository.findAllById(userIds).stream()
                .collect(java.util.stream.Collectors.toMap(
                        User::getId,
                        u -> {
                            String fn = u.getFirstName() != null ? u.getFirstName() : "";
                            String ln = u.getLastName()  != null ? u.getLastName()  : "";
                            String full = (fn + " " + ln).trim();
                            return full.isEmpty() ? u.getEmail() : full;
                        }));

        // Two GROUP BY queries instead of two COUNT queries per section. The counts
        // were not used in the response body below, but they were still executed —
        // 2N round trips of pure waste on every call to this endpoint.
        List<SectionInstanceResponse> result = sections.stream().map(s -> {
            return SectionInstanceResponse.builder()
                    .sectionInstanceId(s.getId())
                    .sectionName(s.getSectionNameSnapshot())
                    .sectionOrderNo(s.getSectionOrderNo())
                    .assignedUserId(s.getAssignedUserId())
                    .assignedUserName(nameMap.get(s.getAssignedUserId()))
                    .submittedAt(s.getSubmittedAt())
                    .submittedBy(s.getSubmittedBy())
                    .submittedByName(nameMap.get(s.getSubmittedBy()))
                    .reopenedAt(s.getReopenedAt())
                    .reviewerSubmittedAt(s.getReviewerSubmittedAt())
                    .reviewerReopenedAt(s.getReviewerReopenedAt())
                    .questions(null) // status view only — no questions loaded
                    .build();
        }).toList();

        return ResponseEntity.ok(ApiResponse.success(result));
    }

    /**
     * Step 5a: Responder marks they have reviewed all answers in a section.
     * Fires ANSWERS_REVIEWED event which completes the first task section checkpoint.
     * Called automatically when the responder opens the review page.
     * Idempotent — safe to call multiple times.
     */
    @PostMapping("/v1/assessments/{assessmentId}/mark-section-complete")
    @Transactional
    @Operation(summary = "Step 5a: fire ANSWERS_REVIEWED section event")
    public ResponseEntity<ApiResponse<Void>> markSectionComplete(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId) {
        Long userId = utilityService.getLoggedInDataContext().getId();
        loadAssessmentInTenant(assessmentId);
        try {
            eventPublisher.publishEvent(
                    com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                            "ANSWERS_REVIEWED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
            log.info("[SECTION-EVENT] ANSWERS_REVIEWED | assessmentId={} | taskId={}", assessmentId, taskId);
        } catch (Exception e) {
            // Idempotent — ignore if section already marked or event doesn't match
            log.debug("[SECTION-EVENT] ANSWERS_REVIEWED skipped | assessmentId={} | reason={}",
                    assessmentId, e.getMessage());
        }
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /**
     * Step 5: Responder publishes their section for CISO review.
     * Fires SECTION_PUBLISHED → completes "Publish section" checkpoint.
     * Called from VendorAssessmentResponderReviewPage when taskRole = RESPONDER step.
     */
    @PostMapping("/v1/assessments/{assessmentId}/publish-section")
    @Operation(summary = "Step 5: fire SECTION_PUBLISHED section event")
    public ResponseEntity<ApiResponse<Void>> publishSection(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId) {
        Long userId = utilityService.getLoggedInDataContext().getId();
        loadAssessmentInTenant(assessmentId);
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "SECTION_PUBLISHED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        log.info("[SECTION-EVENT] SECTION_PUBLISHED | assessmentId={} | taskId={}", assessmentId, taskId);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /**
     * Step 6: Vendor CISO submits the completed assessment to the org.
     *
     * 1. BULK GUARD SWEEP — publishes ModuleSubmitEvent so GuardEvaluationListener
     *    evaluates every question against guard rules after commit. Catches
     *    unanswered questions (TEXT_EMPTY / FILE_NOT_UPLOADED / ANY_ANSWER rules).
     *    Generic: any module uses the same listener — zero code duplication.
     *
     * 2. WORKFLOW EVENTS — fires CISO_REVIEW_COMPLETE + ASSESSMENT_SUBMITTED.
     */
    @PostMapping("/v1/assessments/{assessmentId}/ciso-submit")
    @Transactional  // REQUIRED: GuardEvaluationListener uses @TransactionalEventListener(AFTER_COMMIT).
    // Without an enclosing transaction, ModuleSubmitEvent is silently dropped
    // (fallbackExecution=false is Spring's default) → guard sweep never runs
    // → no action items created for unanswered/flagged questions.
    @Operation(summary = "Step 6: guard sweep + fire CISO_REVIEW_COMPLETE + ASSESSMENT_SUBMITTED")
    public ResponseEntity<ApiResponse<Void>> cisoSubmit(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId) {
        Long userId   = utilityService.getLoggedInDataContext().getId();
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();

        loadAssessmentInTenant(assessmentId);

        // ── 1. Build QuestionContext list for generic guard sweep ─────────────
        // Map questionInstanceId → latest response (null if never answered)
        Map<Long, AssessmentResponse> responseMap =
                responseRepository.findByAssessmentId(assessmentId).stream()
                        .collect(java.util.stream.Collectors.toMap(
                                AssessmentResponse::getQuestionInstanceId,
                                r -> r, (a, b) -> b));

        List<ModuleSubmitEvent.QuestionContext> contexts =
                questionInstanceRepository.findByAssessmentIdOrderByOrderNo(assessmentId)
                        .stream()
                        .map(qi -> {
                            AssessmentResponse r =
                                    responseMap.get(qi.getId());

                            // ── Evidence: a DocumentLink on the question, whatever its type ──
                            // It was checked for FILE_UPLOAD questions only, so a choice or
                            // text answer backed by a file was judged as if it had none, and
                            // KashiGuard raised a finding the evidence already answered.
                            boolean fileUploaded = documentLinkRepository.countActiveAttachments(
                                    "QUESTION_RESPONSE", qi.getId()) > 0;

                            // ── SINGLE/MULTI_CHOICE: resolve option text for OPTION_SELECTED ──
                            // responseText stores option IDs (null or "[4257,4259]") — not text.
                            // GuardEvaluator needs the actual option value strings to match
                            // conditionValue like "No", "Never", "Partially" etc.
                            List<String> selectedOptionValues = new ArrayList<>();
                            if (r != null) {
                                if ("SINGLE_CHOICE".equals(qi.getResponseType())
                                        && r.getSelectedOptionInstanceId() != null) {
                                    // Single choice — one option ID
                                    optionInstanceRepository.findById(r.getSelectedOptionInstanceId())
                                            .map(AssessmentOptionInstance::getOptionValue)
                                            .ifPresent(selectedOptionValues::add);
                                } else if ("MULTI_CHOICE".equals(qi.getResponseType())
                                        && r.getResponseText() != null
                                        && r.getResponseText().startsWith("[")) {
                                    // Multi choice — JSON array of option IDs e.g. "[4257,4259]"
                                    try {
                                        Long[] ids = new com.fasterxml.jackson.databind.ObjectMapper()
                                                .readValue(r.getResponseText(), Long[].class);
                                        for (Long optId : ids) {
                                            optionInstanceRepository.findById(optId)
                                                    .map(AssessmentOptionInstance::getOptionValue)
                                                    .ifPresent(selectedOptionValues::add);
                                        }
                                    } catch (Exception ignored) {}
                                }
                            }

                            // ── Direct assignment: section responder → contributor → null ──
                            // Priority: contributor (question-level) → section responder → null (group fallback).
                            // GuardEvaluator assigns the action item directly to this user,
                            // avoiding inbox noise for the entire VENDOR_RESPONDER group.
                            Long assignedUserId = qi.getAssignedUserId(); // contributor if assigned
                            if (assignedUserId == null && qi.getSectionInstanceId() != null) {
                                // Fall back to section-level responder assignment
                                assignedUserId = sectionInstanceRepository
                                        .findById(qi.getSectionInstanceId())
                                        .map(AssessmentSectionInstance::getAssignedUserId)
                                        .orElse(null);
                            }

                            String navCtx = String.format(
                                    "{\"assigneeRoute\":\"/vendor/assessments/%d/fill?openWork=1\","
                                            + "\"reviewerRoute\":\"/vendor/assessments/%d/responder-review\","
                                            + "\"questionInstanceId\":%d}",
                                    assessmentId, assessmentId, qi.getId());

                            return new ModuleSubmitEvent.QuestionContext(
                                    qi.getQuestionTagSnapshot(),
                                    qi.getId(),
                                    r != null ? r.getResponseText() : null,
                                    fileUploaded,
                                    r != null ? r.getScoreEarned() : null,
                                    navCtx,
                                    selectedOptionValues.isEmpty() ? null : selectedOptionValues,
                                    assignedUserId  // direct assignee — section responder or contributor
                            );
                        })
                        .toList();

        // Publish generic event — GuardEvaluationListener handles sweep after commit
        eventPublisher.publishEvent(new ModuleSubmitEvent(
                "VENDOR_ASSESSMENT", assessmentId, taskId, userId, tenantId, contexts));

        // ── 2. Workflow section events ────────────────────────────────────────
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "CISO_REVIEW_COMPLETE", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "ASSESSMENT_SUBMITTED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        log.info("[SECTION-EVENT] CISO_REVIEW_COMPLETE + ASSESSMENT_SUBMITTED | assessmentId={} | taskId={}",
                assessmentId, taskId);

        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /**
     * Step 7: Org Admin assigns the assessment review to an Org CISO.
     * stepAction=ASSIGN — the actor delegates via the workflow DELEGATE action.
     * This endpoint fires ORG_CISO_ASSIGNED to complete the single section checkpoint
     * and auto-approve the task, advancing to step 8 (Org CISO assigns to reviewers).
     *
     * Called after the org admin selects a CISO and confirms the delegation.
     */
    @PostMapping("/v1/assessments/{assessmentId}/assign-org-ciso")
    @Transactional
    @Operation(summary = "Step 7: Org Admin confirms CISO selection — directly approves task to advance workflow")
    public ResponseEntity<ApiResponse<Void>> assignOrgCiso(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId,
            @RequestParam(required = false) Long cisoUserId) {

        Long userId = utilityService.getLoggedInDataContext().getId();
        loadAssessmentInTenant(assessmentId);

        // Directly approve the task — advances step 7 and triggers step 8 task creation.
        // Step 8 uses PUSH_TO_ROLES with ORG_CISO actor role, so it automatically fans
        // out to all ORG_CISO users without any hardcoded reassignment here.
        TaskActionRequest approveReq =
                new TaskActionRequest();
        approveReq.setTaskInstanceId(taskId);
        approveReq.setActionType(ActionType.APPROVE);
        approveReq.setRemarks("Org CISO assignment confirmed" +
                (cisoUserId != null ? " — cisoUserId=" + cisoUserId : ""));
        workflowEngineService.performAction(approveReq, userId);

        log.info("[ASSIGN-CISO] Step 7 approved | assessmentId={} | taskId={} | cisoUserId={} | by={}",
                assessmentId, taskId, cisoUserId, userId);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /** Step 8: Org CISO confirms all reviewer assignments are done */
    @PostMapping("/v1/assessments/{assessmentId}/confirm-reviewer-assignment")
    @Transactional
    @Operation(summary = "Step 8: fire REVIEWERS_ASSIGNED + REVIEWER_ASSIGNMENT_CONFIRMED section events")
    public ResponseEntity<ApiResponse<Void>> confirmReviewerAssignment(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId) {
        Long userId = utilityService.getLoggedInDataContext().getId();
        loadAssessmentInTenant(assessmentId);
        // Same pattern as step 3 — fire both required section events so the gate passes.
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "REVIEWERS_ASSIGNED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "REVIEWER_ASSIGNMENT_CONFIRMED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        log.info("[SECTION-EVENT] REVIEWERS_ASSIGNED + REVIEWER_ASSIGNMENT_CONFIRMED | assessmentId={} | taskId={}",
                assessmentId, taskId);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /**
     * Step 9: Reviewer assigns a question to a review assistant.
     * PUT /v1/assessments/{assessmentId}/questions/{questionInstanceId}/reviewer-assign
     *
     * Writes to reviewerAssignedUserId — a SEPARATE column from assignedUserId
     * (which holds the vendor contributor assignment from step 4).
     *
     * WHY SEPARATE:
     *   assignedUserId is the vendor contributor — set in step 4, drives the contributor
     *   inbox, sub-task creation, and re-answer flows. Overwriting it with a review
     *   assistant would destroy audit trail, break Send Back flows, and corrupt
     *   contributor-inbox queries across new assessment cycles.
     *
     *   reviewerAssignedUserId is purely an org-side review delegation record.
     *   It survives Send Back, multi-cycle assessments, and future reporting queries.
     */
    @PutMapping("/v1/assessments/{assessmentId}/questions/{questionInstanceId}/reviewer-assign")
    @Transactional
    @Operation(summary = "Step 9: Reviewer assigns question to a review assistant (org-side only)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reviewerAssignQuestion(
            @PathVariable Long assessmentId,
            @PathVariable Long questionInstanceId,
            @RequestBody Map<String, Long> body) {

        Long reviewAssistantId = body.get("userId");
        if (reviewAssistantId == null)
            throw new com.kashi.grc.common.exception.ValidationException("userId is required");
        // Issue 3 — the assignee must satisfy what the workflow step declares.
        // Until this, the ONLY validation of an assignee was that userId is
        // non-null: no side, no role, not even a tenant check. The dropdown was
        // the whole control, and a dropdown is not a control.
        assignmentService.assertAssignable(reviewAssistantId, assessmentId, StepAction.REVIEW);
        // Delegating is the reviewer's, on the step — an assistant cannot pass
        // their questions on, as a contributor cannot reassign theirs.
        accessGuard.assertHasLiveTask(loadAssessmentInTenant(assessmentId),
                utilityService.getLoggedInDataContext().getId(), "delegate a question");

        AssessmentQuestionInstance qi = questionInstanceRepository.findById(questionInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("QuestionInstance", questionInstanceId));
        if (!qi.getAssessmentId().equals(assessmentId))
            throw new com.kashi.grc.common.exception.ValidationException(
                    "QuestionInstance does not belong to assessment " + assessmentId);

        Long prevAssistantId = qi.getReviewerAssignedUserId();
        qi.setReviewerAssignedUserId(reviewAssistantId);
        questionInstanceRepository.save(qi);

        Long tenantId  = utilityService.getLoggedInDataContext().getTenantId();
        Long assignerId = utilityService.getLoggedInDataContext().getId();

        // Close previous assistant's open REVIEWER_ASSIGNMENT item for this question
        if (prevAssistantId != null && !prevAssistantId.equals(reviewAssistantId)) {
            actionItemRepository.findAll(
                            ActionItemSpecification.forTenant(tenantId)
                                    .and(ActionItemSpecification.forEntity(
                                            ActionItem.EntityType.QUESTION_RESPONSE, questionInstanceId))
                                    .and(ActionItemSpecification.open())
                    ).stream()
                    .filter(ai -> "REVIEWER_ASSIGNMENT".equals(ai.getRemediationType())
                            && prevAssistantId.equals(ai.getAssignedTo()))
                    .forEach(ai -> {
                        ai.setStatus(ActionItem.Status.RESOLVED);
                        ai.setResolutionNote("Reassigned to another review assistant");
                        ai.setResolvedAt(LocalDateTime.now());
                        ai.setResolvedBy(assignerId);
                        actionItemRepository.save(ai);
                    });
        }

        // Create ActionItem for the review assistant — their inbox entry
        // navContext → scrolls directly to this question on the review page
        ActionItem item = ActionItem.builder()
                .tenantId(tenantId)
                .createdBy(assignerId)
                .assignedTo(reviewAssistantId)
                .sourceType(ActionItem.SourceType.SYSTEM)
                .sourceId(questionInstanceId)
                .entityType(ActionItem.EntityType.QUESTION_RESPONSE)
                .entityId(questionInstanceId)
                // The assessment the question belongs to. The inbox opens the
                // nav row's route with :id = parentEntityId ?? entityId, so
                // without this a question-level item opened
                // /module/vendor_assessment/{questionId} — "not found".
                .parentEntityType(ActionItem.EntityType.ASSESSMENT)
                .parentEntityId(assessmentId)
                .title(qi.getQuestionTextSnapshot()
                        .substring(0, Math.min(80, qi.getQuestionTextSnapshot().length())))
                .status(ActionItem.Status.OPEN)
                .priority(ActionItem.Priority.MEDIUM)
                .remediationType("REVIEWER_ASSIGNMENT")
                // The SAME ui_navigation rows the workflow tasks use, so one
                // resolver answers for a task and for an action item and a
                // route change is one row, not a code change plus a backfill.
                // nav_context stays for the per-item extras a nav row cannot
                // carry — which question to open, the openWork bypass.
                .navKey("org_assessment_review")
                .assignerNavKey("org_assessment_review")
                .build();
        actionItemRepository.save(item);

        // ── ROUTES POINT AT THE MODULE PAGE, NOT THE HARDCODED JSX ──────────
        // nav_context is written once, at creation, and the action items page
        // navigates by it. So these strings — not ui_navigation — are what sent
        // an assigned contributor to /vendor/assessments/{id}/fill. The module
        // route carries tab, the question to open and the action item, and
        // UniversalModulePage opens the question drawer straight onto it.
        // Rows written before this keep their old route; sql/86 backfills them.
        String navCtx = String.format(
                "{\"assigneeRoute\":\"/module/vendor_assessment/%d?tab=review&questionInstanceId=%d\"" +
                        ",\"reviewerRoute\":\"/module/vendor_assessment/%d?tab=review\"" +
                        ",\"questionInstanceId\":%d,\"assessmentId\":%d}",
                assessmentId, questionInstanceId,
                assessmentId, questionInstanceId, assessmentId);
        item.setNavContext(navCtx);
        actionItemRepository.save(item);

        notificationService.send(reviewAssistantId, "QUESTION_ASSIGNED_FOR_REVIEW",
                "You have been assigned a question to evaluate",
                "QUESTION_RESPONSE", questionInstanceId);

        String name = userRepository.findById(reviewAssistantId)
                .map(u -> {
                    String fn = u.getFirstName() != null ? u.getFirstName() : "";
                    String ln = u.getLastName()  != null ? u.getLastName()  : "";
                    String full = (fn + " " + ln).trim();
                    return full.isEmpty() ? u.getEmail() : full;
                }).orElse(null);

        log.info("[REVIEWER-ASSIGN] qi={} → userId={} | assessmentId={} | actionItemId={}",
                questionInstanceId, reviewAssistantId, assessmentId, item.getId());

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "assessmentId",             assessmentId,
                "questionInstanceId",       questionInstanceId,
                "reviewerAssignedUserId",   reviewAssistantId,
                "reviewerAssignedUserName", name != null ? name : ""
        )));
    }

    /**
     * Step 9: Reviewer removes their review assistant assignment for a question.
     * DELETE /v1/assessments/{assessmentId}/questions/{questionInstanceId}/reviewer-assign
     */
    @DeleteMapping("/v1/assessments/{assessmentId}/questions/{questionInstanceId}/reviewer-assign")
    @Transactional
    @Operation(summary = "Step 9: Remove reviewer assistant assignment from a question")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reviewerUnassignQuestion(
            @PathVariable Long assessmentId,
            @PathVariable Long questionInstanceId) {

        AssessmentQuestionInstance qi = questionInstanceRepository.findById(questionInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("QuestionInstance", questionInstanceId));
        if (!qi.getAssessmentId().equals(assessmentId))
            throw new com.kashi.grc.common.exception.ValidationException(
                    "QuestionInstance does not belong to assessment " + assessmentId);

        qi.setReviewerAssignedUserId(null);
        questionInstanceRepository.save(qi);

        Long tenantId   = utilityService.getLoggedInDataContext().getTenantId();
        Long unassignerId = utilityService.getLoggedInDataContext().getId();

        // Close any open REVIEWER_ASSIGNMENT items for this question
        if (qi.getReviewerAssignedUserId() != null) {
            actionItemRepository.findAll(
                            ActionItemSpecification.forTenant(tenantId)
                                    .and(ActionItemSpecification.forEntity(
                                            ActionItem.EntityType.QUESTION_RESPONSE, questionInstanceId))
                                    .and(ActionItemSpecification.open())
                    ).stream()
                    .filter(ai -> "REVIEWER_ASSIGNMENT".equals(ai.getRemediationType()))
                    .forEach(ai -> {
                        ai.setStatus(ActionItem.Status.RESOLVED);
                        ai.setResolutionNote("Review assistant assignment removed");
                        ai.setResolvedAt(LocalDateTime.now());
                        ai.setResolvedBy(unassignerId);
                        actionItemRepository.save(ai);
                    });
        }

        log.info("[REVIEWER-UNASSIGN] qi={} | assessmentId={}", questionInstanceId, assessmentId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("assessmentId",       assessmentId);
        resp.put("questionInstanceId", questionInstanceId);
        resp.put("reviewerAssignedUserId", null);
        return ResponseEntity.ok(ApiResponse.success(resp));
    }

    /**
     * Step 9: Reviewer saves their evaluation verdict for a single question.
     * PUT /v1/assessments/{assessmentId}/questions/{questionInstanceId}/reviewer-eval
     *
     * Persists PASS / PARTIAL / FAIL to AssessmentResponse.reviewerStatus.
     * Called on every eval button click so verdicts survive page refresh.
     * Idempotent — always overwrites with the latest value.
     */
    @PutMapping("/v1/assessments/{assessmentId}/questions/{questionInstanceId}/reviewer-eval")
    @Transactional
    @Operation(summary = "Save reviewer evaluation verdict for a question (PASS/PARTIAL/FAIL)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> saveReviewerEval(
            @PathVariable Long assessmentId,
            @PathVariable Long questionInstanceId,
            @RequestParam(required = false) Long taskId,
            @RequestBody Map<String, String> body) {

        Long userId = utilityService.getLoggedInDataContext().getId();
        String verdict = body.get("verdict");
        if (verdict == null || !Set.of("PASS","PARTIAL","FAIL").contains(verdict.toUpperCase())) {
            throw new com.kashi.grc.common.exception.ValidationException(
                    "verdict must be PASS, PARTIAL, or FAIL");
        }
        // Tenant, then ownership: a reviewer on the step evaluates anything, a
        // review assistant only the questions delegated to them.
        VendorAssessment evalAssessment = loadAssessmentInTenant(assessmentId);
        AssessmentQuestionInstance evalQi = questionInstanceRepository.findById(questionInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("QuestionInstance", questionInstanceId));
        if (!assessmentId.equals(evalQi.getAssessmentId()))
            throw new com.kashi.grc.common.exception.ValidationException(
                    "QuestionInstance does not belong to assessment " + assessmentId);
        accessGuard.assertCanEvaluate(evalAssessment, evalQi, userId);

        AssessmentResponse response = responseRepository
                .findFirstByAssessmentIdAndQuestionInstanceIdOrderByIdDesc(assessmentId, questionInstanceId)
                .orElseGet(() -> {
                    // Question may not have a response yet (unanswered) — create a shell record
                    Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
                    AssessmentResponse r = AssessmentResponse.builder()
                            .tenantId(tenantId)
                            .assessmentId(assessmentId)
                            .questionInstanceId(questionInstanceId)
                            .build();
                    return responseRepository.save(r);
                });

        response.setReviewerStatus(verdict.toUpperCase());
        responseRepository.save(response);

        // ── EVALUATED IS STARTED, NOT FINISHED ──────────────────────────────
        //
        // This resolved the item outright, mirroring what submitAnswer used to
        // do on the vendor side. I left it alone when I changed that one, on the
        // reasoning that a verdict is a judgement rather than a draft and the
        // assistant has no lock gesture to move it to.
        //
        // The second half was simply wrong — I had not checked.
        // ReviewController has assistantSubmitSection, whose own @Operation says
        // it "mirrors contributorSubmitSection exactly", plus
        // assistant-section-status to read the lock back and reviewer-reopen for
        // the org CISO to clear it. The whole chain is there; only this was out
        // of step.
        //
        // And the first half does not hold either: a verdict can be revised
        // until it is locked, exactly like an answer. Resolving on save meant
        // the assistant's inbox emptied while they were still working and the
        // reviewer saw "done" on an evaluation still being changed.
        //
        // So: evaluating moves it to IN_PROGRESS. assistantSubmitSection closes
        // it, the same way contributorSubmitSection does on the vendor side.
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        actionItemRepository.findAll(
                        ActionItemSpecification.forTenant(tenantId)
                                .and(ActionItemSpecification.assignedTo(userId))
                                .and(ActionItemSpecification.forEntity(
                                        ActionItem.EntityType.QUESTION_RESPONSE, questionInstanceId))
                                .and(ActionItemSpecification.open())
                ).stream()
                .filter(ai -> "REVIEWER_ASSIGNMENT".equals(ai.getRemediationType()))
                .filter(ai -> ai.getStatus() == ActionItem.Status.OPEN)
                .forEach(ai -> {
                    ai.setStatus(ActionItem.Status.IN_PROGRESS);
                    actionItemRepository.save(ai);
                });

        log.info("[REVIEWER-EVAL] {} | assessmentId={} | qi={} | by={}",
                verdict.toUpperCase(), assessmentId, questionInstanceId, userId);

        // NOTE: SCORE_ANSWERS compound-task section gate is no longer fired here.
        // Step 9 task completion is now handled entirely in reviewerSubmitSection:
        // when the reviewer submits their last section, markAllSectionsCompleteForTask()
        // marks ALL snapshotted sections (including SCORE_ANSWERS) complete atomically
        // and auto-approves the task — the same proven pattern used by vendor responders
        // at step 4. Keeping SCORE_ANSWERS here would race against that call and cause
        // double-approval attempts. The verdict saved above is still readable for scoring.

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "questionInstanceId", questionInstanceId,
                "reviewerStatus",     verdict.toUpperCase()
        )));
    }

    /**
     * Step 9: Reviewer marks their evaluation complete (all questions scored + commented).
     *
     * TASK CLOSURE PATTERN — mirrors submitAssessment exactly:
     *
     *   IF step has workflow_step_sections configured (task_section_completions rows exist):
     *     Fire REVIEW_COMMENTS_ADDED event → onSectionEvent marks section complete
     *     → isAllRequiredComplete → autoApproveTask closes the individual reviewer task.
     *
     *   IF step has NO workflow_step_sections (no rows in task_section_completions):
     *     Event fires but onSectionEvent finds no matching snap_completion_event → no-op.
     *     Fall back to direct performAction(APPROVE) — closes the reviewer's task immediately.
     *
     * WHY THIS MATTERS:
     *   Step 9 has N reviewer tasks (one per reviewer). Each reviewer submits independently.
     *   This closes THEIR task only. The step itself stays IN_PROGRESS until ALL reviewer
     *   tasks are approved. That is correct — the step advances to step 10 when the last
     *   reviewer submits. This mirrors how vendor contributor tasks work in step 4.
     */
    /**
     * POST /v1/assessments/{assessmentId}/reset-reviewer-sections
     *
     * Admin: clear reviewer_submitted_at on all sections assigned to a specific
     * reviewer so they can re-submit their sections after a task reset.
     *
     * Called AFTER POST /v1/workflow-instances/{id}/tasks/{taskId}/reset.
     * Together they give the reviewer a clean slate without touching answers
     * or evaluations already saved.
     *
     * @param assignedUserId the reviewer whose section submissions to clear.
     *                       If omitted, clears ALL reviewer submissions for this assessment.
     */
    @PostMapping("/v1/assessments/{assessmentId}/reset-reviewer-sections")
    @Transactional
    @Operation(summary = "Admin: clear reviewer section submissions so the reviewer can re-submit")
    public ResponseEntity<ApiResponse<Map<String, Object>>> resetReviewerSections(
            @PathVariable Long assessmentId,
            @RequestParam(required = false) Long assignedUserId) {

        AssessmentTemplateInstance ti = templateInstanceRepository
                .findByAssessmentId(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("TemplateInstance", assessmentId));

        List<AssessmentSectionInstance> sections = assignedUserId != null
                ? sectionInstanceRepository
                  .findByTemplateInstanceIdAndReviewerAssignedUserIdOrderBySectionOrderNo(
                          ti.getId(), assignedUserId)
                : sectionInstanceRepository
                  .findByTemplateInstanceIdOrderBySectionOrderNo(ti.getId());

        int cleared = 0;
        for (AssessmentSectionInstance sec : sections) {
            if (sec.getReviewerSubmittedAt() != null) {
                sec.setReviewerSubmittedAt(null);
                sec.setReviewerSubmittedBy(null);
                sec.setReviewerReopenedAt(LocalDateTime.now());
                sec.setReviewerReopenedBy(utilityService.getLoggedInDataContext().getId());
                cleared++;
            }
        }
        sectionInstanceRepository.saveAll(sections);

        log.info("[ADMIN] reset-reviewer-sections | assessmentId={} | assignedUserId={} | cleared={}",
                assessmentId, assignedUserId, cleared);

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "assessmentId",  assessmentId,
                "assignedUserId", assignedUserId,
                "sectionsCleared", cleared
        )));
    }

    @PostMapping("/v1/assessments/{assessmentId}/complete-reviewer-evaluation")
    @Transactional
    @Operation(summary = "Step 9: mark reviewer evaluation complete — closes individual reviewer task")
    public ResponseEntity<ApiResponse<Void>> completeReviewerEvaluation(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId) {
        Long userId = utilityService.getLoggedInDataContext().getId();
        loadAssessmentInTenant(assessmentId);

        // Fire the section event — works when step 9 has workflow_step_sections configured.
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "REVIEW_COMMENTS_ADDED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));

        // Fallback: if step 9 has no sections configured, the event does nothing.
        // Fall back to direct APPROVE — closes the reviewer's own task.
        // This is the same pattern as submitAssessment's hasSections fallback.
        if (!sectionCompletionService.hasSections(taskId)) {
            log.warn("[REVIEWER-EVAL] No sections configured for task {} — falling back to direct APPROVE", taskId);
            TaskActionRequest req =
                    new TaskActionRequest();
            req.setTaskInstanceId(taskId);
            req.setActionType(ActionType.APPROVE);
            req.setRemarks("Reviewer evaluation complete — task approved");
            try {
                workflowEngineService.performAction(req, userId);
            } catch (BusinessException e) {
                // TASK_TERMINAL: already approved (idempotent — ignore)
                if (!"TASK_TERMINAL".equals(e.getErrorCode())) throw e;
            }
        }

        log.info("[REVIEWER-EVAL] Complete | assessmentId={} | taskId={} | by={}", assessmentId, taskId, userId);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /** Step 10: Reviewer marks section scores consolidated */
    @PostMapping("/v1/assessments/{assessmentId}/consolidate-scores")
    @Transactional
    @Operation(summary = "Step 10: recalculate total score, persist, and fire SCORES_CONSOLIDATED event")
    public ResponseEntity<ApiResponse<Void>> consolidateScores(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId) {
        Long userId = utilityService.getLoggedInDataContext().getId();
        VendorAssessment assessment = loadAssessmentInTenant(assessmentId);

        // Recalculate total earned score applying reviewer verdicts:
        // PASS → full credit, PARTIAL → 50% credit, FAIL → 0, PENDING → full credit.
        // This is the authoritative score that gets persisted and flows into all reports.
        //
        // Earned AND possible, through the same sync the report and issue
        // closure use. Setting only the earned score left totalPossibleScore
        // null, and compliancePercent — earned / possible — is null whenever
        // possible is, so the consolidated score never appeared anywhere.
        scoreSyncService.syncAssessmentScore(assessmentId, assessment.getTenantId());
        log.info("[CONSOLIDATE] score synced | earned={} possible={} | assessmentId={}",
                assessment.getTotalEarnedScore(), assessment.getTotalPossibleScore(), assessmentId);

        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "SCORES_CONSOLIDATED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        log.info("[SECTION-EVENT] SCORES_CONSOLIDATED | assessmentId={} | taskId={}", assessmentId, taskId);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /** Step 10: Reviewer saves consolidated findings text */
    @PostMapping("/v1/assessments/{assessmentId}/document-findings")
    @Transactional
    @Operation(summary = "Step 10: append reviewer findings (all reviewers' findings are preserved)")
    public ResponseEntity<ApiResponse<Void>> documentFindings(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId,
            @RequestBody(required = false) Map<String, String> body) {
        Long userId = utilityService.getLoggedInDataContext().getId();
        VendorAssessment assessment = loadAssessmentInTenant(assessmentId);
        String findings = body != null ? body.getOrDefault("findings", "") : "";
        if (!findings.isBlank()) {
            // Resolve reviewer name for the findings header
            String reviewerName = userRepository.findById(userId).map(u -> {
                String fn = u.getFirstName() != null ? u.getFirstName() : "";
                String ln = u.getLastName()  != null ? u.getLastName()  : "";
                String full = (fn + " " + ln).trim();
                return full.isEmpty() ? u.getEmail() : full;
            }).orElse("Reviewer #" + userId);

            String datestamp = java.time.LocalDate.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy"));

            // Build the new section header and content
            String section = "--- " + reviewerName + " · " + datestamp + " ---\n" + findings.trim();

            // Append to existing findings (preserve all previous reviewers' contributions)
            String existing = assessment.getReviewFindings();
            String combined = (existing != null && !existing.isBlank())
                    ? existing.trim() + "\n\n" + section
                    : section;

            assessment.setReviewFindings(combined);
            assessmentRepository.save(assessment);
            log.info("[FINDINGS] Appended {} chars | assessmentId={} | reviewer={}", findings.length(), assessmentId, reviewerName);
        }
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "FINDINGS_DOCUMENTED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        log.info("[SECTION-EVENT] FINDINGS_DOCUMENTED | assessmentId={} | taskId={}", assessmentId, taskId);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /**
     * The reviewer-adjusted score as it stands now, and the rating it suggests.
     *
     * Read-only and computed live from the responses, so it is right before
     * anything has been consolidated and on assessments whose stored
     * totalPossibleScore was never written. Used by the consolidate and risk
     * rating dialogs, which show the score and pre-select the suggestion; the
     * CISO may pick any other rating.
     *
     * Suggestion bands are the review page's: 80%+ LOW, 60%+ MEDIUM,
     * 40%+ HIGH, below that CRITICAL. Null when there is nothing to score.
     */
    @GetMapping("/v1/assessments/{assessmentId}/score-summary")
    @Transactional(readOnly = true)
    @Operation(summary = "Live reviewer-adjusted score, compliance % and suggested risk rating")
    public ResponseEntity<ApiResponse<Map<String, Object>>> scoreSummary(@PathVariable Long assessmentId) {
        VendorAssessment assessment = loadAssessmentInTenant(assessmentId);
        Double earned   = responseRepository.sumReviewerAdjustedScoreByAssessmentId(assessmentId);
        Double possible = questionInstanceRepository.sumWeightByAssessmentId(assessmentId);
        double e = earned   != null ? earned   : 0.0;
        double p = possible != null ? possible : 0.0;
        Integer pct = p > 0 ? (int) Math.round(e / p * 100) : null;
        String suggested = pct == null ? null
                : pct >= 80 ? "LOW" : pct >= 60 ? "MEDIUM" : pct >= 40 ? "HIGH" : "CRITICAL";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assessmentId",        assessmentId);
        out.put("vendorId",            assessment.getVendorId());   // the rating dialog's certificate check
        out.put("earnedScore",         e);
        out.put("possibleScore",       p);
        out.put("compliancePct",       pct);
        out.put("suggestedRiskRating", suggested);
        out.put("riskRating",          assessment.getRiskRating());
        out.put("reviewFindings",      assessment.getReviewFindings());
        templateInstanceRepository.findByAssessmentId(assessmentId).ifPresent(ti -> {
            List<AssessmentSectionInstance> secs =
                    sectionInstanceRepository.findByTemplateInstanceIdOrderBySectionOrderNo(ti.getId());
            out.put("sectionsTotal",  secs.size());
            out.put("totalQuestions", secs.stream()
                    .mapToLong(sec -> questionInstanceRepository.findBySectionInstanceIdOrderByOrderNo(sec.getId()).size())
                    .sum());
        });
        out.put("answeredQuestions",   responseRepository.countAnsweredByAssessmentId(assessmentId));
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    /** Step 11: Org CISO approves the consolidated review */
    @PostMapping("/v1/assessments/{assessmentId}/ciso-approve")
    @Transactional
    @Operation(summary = "Step 11: fire CISO_APPROVED section event")
    public ResponseEntity<ApiResponse<Void>> cisoApprove(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId) {
        Long userId = utilityService.getLoggedInDataContext().getId();
        VendorAssessment approved = loadAssessmentInTenant(assessmentId);
        // The vendor's tier may require a current SOC 2 report / ISO 27001
        // certificate; refuse the final approval until it is on file.
        certificateService.requireForApproval(approved.getTenantId(), approved.getVendorId());
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "CISO_APPROVED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        log.info("[SECTION-EVENT] CISO_APPROVED | assessmentId={} | taskId={}", assessmentId, taskId);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /** Step 11: Org CISO assigns a risk rating to the vendor */
    @PostMapping("/v1/assessments/{assessmentId}/risk-rating")
    @Transactional
    @Operation(summary = "Step 11: save risk rating and fire RISK_RATING_ASSIGNED event")
    public ResponseEntity<ApiResponse<Void>> assignRiskRating(
            @PathVariable Long assessmentId,
            @RequestParam Long taskId,
            @RequestParam(required = false) String riskRating,
            @RequestBody(required = false) Map<String, String> body) {
        Long userId = utilityService.getLoggedInDataContext().getId();
        VendorAssessment assessment = loadAssessmentInTenant(assessmentId);

        // ── THE RATING MAY ARRIVE AS A QUERY PARAM OR IN A BODY ─────────────
        //
        // The query param is how VendorAssessmentFillPage has always called
        // this and is untouched — it still wins when present, so that page
        // behaves exactly as it does today.
        //
        // The body is for the module screen. A seeded ui_action with a
        // __formKey opens a DynamicForm whose values are POSTed as JSON, and a
        // @RequestParam cannot see those. Accepting both is one line here
        // against either a second endpoint doing the same work or a form
        // mechanism that writes query strings, and the validation below is
        // shared by both paths rather than duplicated.
        if ((riskRating == null || riskRating.isBlank()) && body != null) {
            riskRating = body.get("riskRating");
        }
        if (riskRating == null || riskRating.isBlank()) {
            throw new BusinessException("RISK_RATING_REQUIRED",
                    "riskRating is required — pass it as a query parameter or in the body.");
        }

        Set<String> validRatings = Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL");
        if (!validRatings.contains(riskRating.toUpperCase())) {
            throw new BusinessException("INVALID_RISK_RATING",
                    "riskRating must be one of: LOW, MEDIUM, HIGH, CRITICAL");
        }
        // Assigning the rating is also the approval (see below), so the same
        // certificate rule applies here — checked before anything is saved.
        certificateService.requireForApproval(assessment.getTenantId(), assessment.getVendorId());
        assessment.setRiskRating(riskRating.toUpperCase());
        assessmentRepository.save(assessment);
        // Earned and possible together, so the score saved with the rating is
        // complete — see consolidateScores.
        scoreSyncService.syncAssessmentScore(assessmentId, assessment.getTenantId());
        log.info("[RISK-RATING] {} | assessmentId={} | by={}", riskRating.toUpperCase(), assessmentId, userId);
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "RISK_RATING_ASSIGNED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        // ── ASSIGNING THE RATING IS THE APPROVAL ─────────────────────────
        // The CISO's step owes two gates, the rating and the approval, and the
        // review page always closed both with one button (rating, then
        // ciso-approve). As two separate header actions the CISO could assign
        // a rating and leave the step open. Firing the approval here keeps the
        // one-gesture behaviour; on a step with no CISO_APPROVED gate the
        // section service logs it and does nothing, and a task the rating has
        // already completed ignores it as terminal.
        eventPublisher.publishEvent(
                com.kashi.grc.workflow.event.TaskSectionEvent.sectionDone(
                        "CISO_APPROVED", taskId, userId, "VENDOR_ASSESSMENT", assessmentId));
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    // ══════════════════════════════════════════════════════════════
    // SECTION + QUESTION ASSIGNMENT (logic unchanged)
    // ══════════════════════════════════════════════════════════════

    @PutMapping("/v1/assessments/{assessmentId}/sections/{sectionInstanceId}/assign")
    @Transactional
    @Operation(summary = "Step 4 — CISO assigns section to Responder")
    public ResponseEntity<ApiResponse<Map<String, Object>>> assignSection(
            @PathVariable Long assessmentId,
            @PathVariable Long sectionInstanceId,
            @RequestBody Map<String, Long> body) {

        Long userId = body.get("userId");
        if (userId == null)
            throw new com.kashi.grc.common.exception.ValidationException("userId is required");
        // Issue 3 — see the note on assignQuestion. Note that `userId` here is
        // the ASSIGNEE, not the caller: this method shadows the name used for
        // the logged-in user everywhere else in this controller.
        assignmentService.assertAssignable(userId, assessmentId, StepAction.FILL);

        AssessmentSectionInstance si = sectionInstanceRepository.findById(sectionInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("SectionInstance", sectionInstanceId));

        AssessmentTemplateInstance ti = templateInstanceRepository
                .findByAssessmentId(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("TemplateInstance for assessment", assessmentId));

        if (!si.getTemplateInstanceId().equals(ti.getId()))
            throw new com.kashi.grc.common.exception.ValidationException(
                    "SectionInstance does not belong to assessment " + assessmentId);

        si.setAssignedUserId(userId);
        sectionInstanceRepository.save(si);

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "assessmentId",      assessmentId,
                "sectionInstanceId", sectionInstanceId,
                "assignedUserId",    userId,
                "message",           "Section assigned successfully"
        )));
    }

    /**
     * Bulk-assign several questions to ONE review assistant in a single call.
     *
     *   PUT /v1/assessments/{assessmentId}/questions/reviewer-assign-batch
     *   Body: { "userId": 123, "questionInstanceIds": [11, 12, 13] }
     *
     * Org-side mirror of assignQuestionsBatch. Delegates each question to
     * reviewerAssignQuestion so the REVIEWER_ASSIGNMENT action item, previous-
     * assistant cleanup and notification behaviour are identical to assigning
     * one at a time — one action item per question, as on the contributor side.
     *
     * Whole batch validated before any write (@Transactional rolls back on a
     * bad id). No route ambiguity: the single endpoint carries an extra segment.
     */
    @PutMapping("/v1/assessments/{assessmentId}/questions/reviewer-assign-batch")
    @Transactional
    @Operation(summary = "Step 9 — Reviewer assigns multiple questions to one review assistant")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reviewerAssignQuestionsBatch(
            @PathVariable Long assessmentId,
            @RequestBody Map<String, Object> body) {

        Long assistantId = body.get("userId") instanceof Number n ? n.longValue() : null;
        // Issue 3 — the assignee must satisfy what the workflow step declares.
        // Until this, the ONLY validation of an assignee was that userId is
        // non-null: no side, no role, not even a tenant check. The dropdown was
        // the whole control, and a dropdown is not a control.
        assignmentService.assertAssignable(assistantId, assessmentId, StepAction.REVIEW);
        if (assistantId == null)
            throw new com.kashi.grc.common.exception.ValidationException("userId is required");

        @SuppressWarnings("unchecked")
        List<Number> rawIds = (List<Number>) body.get("questionInstanceIds");
        if (rawIds == null || rawIds.isEmpty())
            throw new com.kashi.grc.common.exception.ValidationException("questionInstanceIds is required");

        List<Long> questionIds = rawIds.stream()
                .filter(Objects::nonNull)
                .map(Number::longValue)
                .distinct()
                .toList();

        // Validate the whole batch up front so a bad id never leaves a partial assignment.
        for (Long qId : questionIds) {
            AssessmentQuestionInstance qi = questionInstanceRepository.findById(qId)
                    .orElseThrow(() -> new ResourceNotFoundException("QuestionInstance", qId));
            if (!qi.getAssessmentId().equals(assessmentId))
                throw new com.kashi.grc.common.exception.ValidationException(
                        "QuestionInstance " + qId + " does not belong to assessment " + assessmentId);
        }

        Map<String, Long> single = new HashMap<>();
        single.put("userId", assistantId);
        for (Long qId : questionIds) {
            reviewerAssignQuestion(assessmentId, qId, single);
        }

        log.info("[REVIEWER-ASSIGN-QUESTIONS-BATCH] {} question(s) -> assistantId={} | assessmentId={}",
                questionIds.size(), assistantId, assessmentId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("assessmentId",             assessmentId);
        resp.put("reviewerAssignedUserId",   assistantId);
        resp.put("questionInstanceIds",      questionIds);
        resp.put("assigned",                 questionIds.size());
        resp.put("message",                  questionIds.size() + " question(s) assigned to review assistant");
        return ResponseEntity.ok(ApiResponse.success(resp));
    }

    /**
     * Bulk-assign several sections to ONE Responder in a single call.
     *
     *   PUT /v1/assessments/{assessmentId}/sections/assign-batch
     *   Body: { "userId": 123, "sectionInstanceIds": [11, 12, 13] }
     *
     * Mirrors assignQuestionsBatch. No route ambiguity with the single-section
     * endpoint above — that one is /sections/{id}/assign (3 trailing segments),
     * this is /sections/assign-batch (2).
     *
     * The whole batch is validated BEFORE any write, so one bad id rolls the
     * transaction back rather than leaving half the sections assigned. Duplicate
     * ids in the payload are collapsed.
     */
    @PutMapping("/v1/assessments/{assessmentId}/sections/assign-batch")
    @Transactional
    @Operation(summary = "Step 4 — CISO assigns multiple sections to one Responder at once")
    public ResponseEntity<ApiResponse<Map<String, Object>>> assignSectionsBatch(
            @PathVariable Long assessmentId,
            @RequestBody Map<String, Object> body) {

        Long responderId = body.get("userId") instanceof Number n ? n.longValue() : null;
        // Issue 3 — the assignee must satisfy what the workflow step declares.
        // Until this, the ONLY validation of an assignee was that userId is
        // non-null: no side, no role, not even a tenant check. The dropdown was
        // the whole control, and a dropdown is not a control.
        assignmentService.assertAssignable(responderId, assessmentId, StepAction.FILL);
        if (responderId == null)
            throw new com.kashi.grc.common.exception.ValidationException("userId is required");

        @SuppressWarnings("unchecked")
        List<Number> rawIds = (List<Number>) body.get("sectionInstanceIds");
        if (rawIds == null || rawIds.isEmpty())
            throw new com.kashi.grc.common.exception.ValidationException("sectionInstanceIds is required");

        AssessmentTemplateInstance ti = templateInstanceRepository
                .findByAssessmentId(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("TemplateInstance for assessment", assessmentId));

        List<Long> sectionIds = rawIds.stream()
                .filter(Objects::nonNull)
                .map(Number::longValue)
                .distinct()
                .toList();

        List<AssessmentSectionInstance> targets = new ArrayList<>();
        for (Long sid : sectionIds) {
            AssessmentSectionInstance si = sectionInstanceRepository.findById(sid)
                    .orElseThrow(() -> new ResourceNotFoundException("SectionInstance", sid));
            if (!si.getTemplateInstanceId().equals(ti.getId()))
                throw new com.kashi.grc.common.exception.ValidationException(
                        "SectionInstance " + sid + " does not belong to assessment " + assessmentId);
            targets.add(si);
        }

        targets.forEach(si -> si.setAssignedUserId(responderId));
        sectionInstanceRepository.saveAll(targets);

        log.info("[ASSIGN-SECTIONS-BATCH] {} section(s) -> userId={} | assessmentId={}",
                targets.size(), responderId, assessmentId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("assessmentId",       assessmentId);
        resp.put("assignedUserId",     responderId);
        resp.put("sectionInstanceIds", sectionIds);
        resp.put("assigned",           targets.size());
        resp.put("message",            targets.size() + " section(s) assigned");
        return ResponseEntity.ok(ApiResponse.success(resp));
    }

    @DeleteMapping("/v1/assessments/{assessmentId}/questions/{questionInstanceId}/assign")
    @Transactional
    @Operation(summary = "Step 4 — Responder unassigns a question from its contributor")
    public ResponseEntity<ApiResponse<Map<String, Object>>> unassignQuestion(
            @PathVariable Long assessmentId,
            @PathVariable Long questionInstanceId) {

        AssessmentQuestionInstance qi = questionInstanceRepository.findById(questionInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("QuestionInstance", questionInstanceId));
        if (!qi.getAssessmentId().equals(assessmentId))
            throw new com.kashi.grc.common.exception.ValidationException(
                    "QuestionInstance does not belong to assessment " + assessmentId);

        Long prevContributorId = qi.getAssignedUserId();
        qi.setAssignedUserId(null);
        questionInstanceRepository.save(qi);

        if (prevContributorId != null) {
            Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
            Long unassignerId = utilityService.getLoggedInDataContext().getId();

            // Close the contributor's open CONTRIBUTOR_ASSIGNMENT ActionItem for this question
            actionItemRepository.findAll(
                            ActionItemSpecification.forTenant(tenantId)
                                    .and(ActionItemSpecification.forEntity(
                                            ActionItem.EntityType.QUESTION_RESPONSE, questionInstanceId))
                                    .and(ActionItemSpecification.open())
                    ).stream()
                    .filter(ai -> "CONTRIBUTOR_ASSIGNMENT".equals(ai.getRemediationType())
                            && prevContributorId.equals(ai.getAssignedTo()))
                    .forEach(ai -> {
                        ai.setStatus(ActionItem.Status.RESOLVED);
                        ai.setResolutionNote("Contributor unassigned from question");
                        ai.setResolvedAt(LocalDateTime.now());
                        ai.setResolvedBy(unassignerId);
                        actionItemRepository.save(ai);
                    });

            // Legacy sub-task cleanup
            long remaining = questionInstanceRepository.findByAssessmentIdOrderByOrderNo(assessmentId)
                    .stream().filter(q -> prevContributorId.equals(q.getAssignedUserId())).count();
            if (remaining == 0) {
                closeContributorTask(assessmentId, prevContributorId,
                        "All assigned questions removed — contributor access revoked");
            }
        }

        log.info("[UNASSIGN] Question unassigned | questionInstanceId={} | assessmentId={}",
                questionInstanceId, assessmentId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("assessmentId",       assessmentId);
        resp.put("questionInstanceId", questionInstanceId);
        resp.put("assignedUserId",     null);
        resp.put("message",            "Contributor unassigned");
        return ResponseEntity.ok(ApiResponse.success(resp));
    }

    @PutMapping("/v1/assessments/{assessmentId}/questions/{questionInstanceId}/assign")
    @Transactional
    @Operation(summary = "Step 4 — Responder assigns a single question to a Contributor")
    public ResponseEntity<ApiResponse<Map<String, Object>>> assignQuestion(
            @PathVariable Long assessmentId,
            @PathVariable Long questionInstanceId,
            @RequestBody Map<String, Long> body) {

        Long contributorId = body.get("userId");
        if (contributorId == null)
            throw new com.kashi.grc.common.exception.ValidationException("userId is required");
        // Issue 3 — the assignee must satisfy what the workflow step declares.
        // Until this, the ONLY validation of an assignee was that userId is
        // non-null: no side, no role, not even a tenant check. The dropdown was
        // the whole control, and a dropdown is not a control.
        assignmentService.assertAssignable(contributorId, assessmentId, StepAction.FILL);

        AssessmentQuestionInstance qi = questionInstanceRepository.findById(questionInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("QuestionInstance", questionInstanceId));
        if (!qi.getAssessmentId().equals(assessmentId))
            throw new com.kashi.grc.common.exception.ValidationException(
                    "QuestionInstance does not belong to assessment " + assessmentId);

        Long assignerId = utilityService.getLoggedInDataContext().getId();
        doAssignQuestion(qi, contributorId, assessmentId, assignerId);

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "assessmentId",       assessmentId,
                "questionInstanceId", questionInstanceId,
                "assignedUserId",     contributorId,
                "message",            "Question assigned to contributor"
        )));
    }

    /**
     * Batch-assign multiple questions to a contributor in one call.
     * PUT /v1/assessments/{assessmentId}/questions/assign-batch
     * Body: { "userId": 123, "questionInstanceIds": [1, 2, 3] }
     */
    @PutMapping("/v1/assessments/{assessmentId}/questions/assign-batch")
    @Transactional
    @Operation(summary = "Step 4 — Responder assigns multiple questions to a Contributor at once")
    public ResponseEntity<ApiResponse<Map<String, Object>>> assignQuestionsBatch(
            @PathVariable Long assessmentId,
            @RequestBody Map<String, Object> body) {

        Long contributorId = body.get("userId") instanceof Number n ? n.longValue() : null;
        // Issue 3 — the assignee must satisfy what the workflow step declares.
        // Until this, the ONLY validation of an assignee was that userId is
        // non-null: no side, no role, not even a tenant check. The dropdown was
        // the whole control, and a dropdown is not a control.
        assignmentService.assertAssignable(contributorId, assessmentId, StepAction.FILL);
        if (contributorId == null)
            throw new com.kashi.grc.common.exception.ValidationException("userId is required");

        @SuppressWarnings("unchecked")
        List<Integer> rawIds = (List<Integer>) body.get("questionInstanceIds");
        if (rawIds == null || rawIds.isEmpty())
            throw new com.kashi.grc.common.exception.ValidationException("questionInstanceIds is required");

        Long assignerId = utilityService.getLoggedInDataContext().getId();
        List<Long> questionIds = rawIds.stream().map(Integer::longValue).toList();

        for (Long qId : questionIds) {
            AssessmentQuestionInstance qi = questionInstanceRepository.findById(qId)
                    .orElseThrow(() -> new ResourceNotFoundException("QuestionInstance", qId));
            if (!qi.getAssessmentId().equals(assessmentId))
                throw new com.kashi.grc.common.exception.ValidationException(
                        "QuestionInstance " + qId + " does not belong to assessment " + assessmentId);
            doAssignQuestion(qi, contributorId, assessmentId, assignerId);
        }

        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "assessmentId",    assessmentId,
                "assignedUserId",  contributorId,
                "assigned",        questionIds.size(),
                "message",         questionIds.size() + " question(s) assigned to contributor"
        )));
    }

    /**
     * Shared logic: assign one question to a contributor and ensure they have
     * a sub-task on the current FILL step so it appears in their inbox.
     */
    private void doAssignQuestion(AssessmentQuestionInstance qi, Long contributorId,
                                  Long assessmentId, Long assignerId) {
        if (contributorId.equals(qi.getAssignedUserId())) return; // idempotent

        Long prevContributorId = qi.getAssignedUserId();
        qi.setAssignedUserId(contributorId);
        questionInstanceRepository.save(qi);

        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();

        // ── Reassignment cleanup ──────────────────────────────────────────────────
        if (prevContributorId != null && !prevContributorId.equals(contributorId)) {

            // Close the previous contributor's open CONTRIBUTOR_ASSIGNMENT item
            // for this specific question
            actionItemRepository.findAll(
                            ActionItemSpecification.forTenant(tenantId)
                                    .and(ActionItemSpecification.forEntity(
                                            ActionItem.EntityType.QUESTION_RESPONSE, qi.getId()))
                                    .and(ActionItemSpecification.open())
                    ).stream()
                    .filter(ai -> "CONTRIBUTOR_ASSIGNMENT".equals(ai.getRemediationType())
                            && prevContributorId.equals(ai.getAssignedTo()))
                    .forEach(ai -> {
                        ai.setStatus(ActionItem.Status.RESOLVED);
                        ai.setResolutionNote("Reassigned to another contributor");
                        ai.setResolvedAt(LocalDateTime.now());
                        ai.setResolvedBy(assignerId);
                        actionItemRepository.save(ai);
                    });

            // Legacy sub-task cleanup — close if previous contributor has no
            // remaining questions anywhere in this assessment
            long remaining = questionInstanceRepository
                    .findByAssessmentIdOrderByOrderNo(assessmentId)
                    .stream()
                    .filter(q -> prevContributorId.equals(q.getAssignedUserId()))
                    .count();
            if (remaining == 0) {
                closeContributorTask(assessmentId, prevContributorId,
                        "All questions reassigned to another contributor");
            }
        }

        // ── Create ActionItem for the new contributor ─────────────────────────────
        // One ActionItem per question — this is the contributor's trackable inbox item.
        // Does NOT include openWork=1. Section lock still applies — the contributor
        // sees read-only if the section was submitted before they answer.
        // openWork=1 is reserved exclusively for REVISION_REQUEST (formal re-answer bypass).
        //
        // navContext references the ActionItem's own ID so the fill page can resolve
        // isAssignmentEntry correctly (separate from isRevisionEntry).
        // We save twice: first to get the generated ID, then to write navContext with it.

        ActionItem item = ActionItem.builder()
                .tenantId(tenantId)
                .createdBy(assignerId)
                .assignedTo(contributorId)
                .sourceType(ActionItem.SourceType.SYSTEM)
                .sourceId(qi.getId())
                .entityType(ActionItem.EntityType.QUESTION_RESPONSE)
                .entityId(qi.getId())
                // The assessment the question belongs to. The inbox opens the
                // nav row's route with :id = parentEntityId ?? entityId, so
                // without this a question-level item opened
                // /module/vendor_assessment/{questionId} — "not found".
                .parentEntityType(ActionItem.EntityType.ASSESSMENT)
                .parentEntityId(assessmentId)
                .title(qi.getQuestionTextSnapshot()
                        .substring(0, Math.min(80, qi.getQuestionTextSnapshot().length())))
                .status(ActionItem.Status.OPEN)
                .priority(ActionItem.Priority.MEDIUM)
                .remediationType("CONTRIBUTOR_ASSIGNMENT")
                // The SAME ui_navigation rows the workflow tasks use, so one
                // resolver answers for a task and for an action item and a
                // route change is one row, not a code change plus a backfill.
                // nav_context stays for the per-item extras a nav row cannot
                // carry — which question to open, the openWork bypass.
                .navKey("vendor_assessment_fill")
                .assignerNavKey("vendor_assessment_assign")
                .build();
        actionItemRepository.save(item); // generates item.getId()

        // ── ROUTES POINT AT THE MODULE PAGE, NOT THE HARDCODED JSX ──────────
        // nav_context is written once, at creation, and the action items page
        // navigates by it. So these strings — not ui_navigation — are what sent
        // an assigned contributor to /vendor/assessments/{id}/fill. The module
        // route carries tab, the question to open and the action item, and
        // UniversalModulePage opens the question drawer straight onto it.
        // Rows written before this keep their old route; sql/86 backfills them.
        String navCtx = String.format(
                "{\"assigneeRoute\":\"/module/vendor_assessment/%d?tab=fill" +
                        "&actionItemId=%d&questionInstanceId=%d\"" +
                        ",\"reviewerRoute\":\"/module/vendor_assessment/%d?tab=fill\"" +
                        ",\"questionInstanceId\":%d,\"assessmentId\":%d}",
                assessmentId, item.getId(), qi.getId(),
                assessmentId, qi.getId(), assessmentId);
        item.setNavContext(navCtx);
        actionItemRepository.save(item);

        notificationService.send(contributorId, "QUESTION_ASSIGNED",
                "You have been assigned a question to answer",
                "QUESTION_RESPONSE", qi.getId());

        log.info("[CONTRIBUTOR] ActionItem created | itemId={} | contributorId={} | qi={} | assessmentId={}",
                item.getId(), contributorId, qi.getId(), assessmentId);
    }

    @GetMapping("/v1/assessments/{assessmentId}/my-sections")
    @Transactional(readOnly = true)
    @Operation(summary = "Responder fetches their assigned sections with questions")
    public ResponseEntity<ApiResponse<List<SectionInstanceResponse>>> getMySections(
            @PathVariable Long assessmentId) {

        Long userId = utilityService.getLoggedInDataContext().getId();

        AssessmentTemplateInstance ti = templateInstanceRepository
                .findByAssessmentId(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("TemplateInstance for assessment", assessmentId));

        List<AssessmentSectionInstance> rawSections =
                sectionInstanceRepository.findByTemplateInstanceIdAndAssignedUserIdOrderBySectionOrderNo(ti.getId(), userId);

        // ── Bulk-load all data upfront to eliminate N+1 queries ──────────────
        // FIX: all userRepository.findById, responseRepository.findFirst, and
        // documentLinkRepository.countActiveAttachments calls inside the per-question
        // loop were each firing a separate DB query — O(N) per question.
        // Pre-loading everything here reduces it to a fixed number of bulk queries.

        // Bulk-load all questions for all sections at once (1 query)
        Set<Long> sectionInstanceIds = rawSections.stream()
                .map(AssessmentSectionInstance::getId).collect(java.util.stream.Collectors.toSet());
        List<AssessmentQuestionInstance> allQuestions = sectionInstanceIds.isEmpty()
                ? List.of()
                : questionInstanceRepository.findBySectionInstanceIdInOrderByOrderNo(sectionInstanceIds);

        // Bulk-load all responses for this assessment (1 query)
        Map<Long, AssessmentResponse> responseByQiId = responseRepository.findByAssessmentId(assessmentId)
                .stream().collect(java.util.stream.Collectors.toMap(
                        AssessmentResponse::getQuestionInstanceId, r -> r, (a, b) -> b));

        // Collect all user IDs we'll need for name resolution
        Set<Long> allUserIds = new HashSet<>();
        rawSections.forEach(s -> {
            if (s.getAssignedUserId() != null) allUserIds.add(s.getAssignedUserId());
            if (s.getSubmittedBy()    != null) allUserIds.add(s.getSubmittedBy());
        });
        allQuestions.forEach(qi -> {
            if (qi.getAssignedUserId()         != null) allUserIds.add(qi.getAssignedUserId());
            if (qi.getReviewerAssignedUserId()  != null) allUserIds.add(qi.getReviewerAssignedUserId());
        });
        responseByQiId.values().forEach(r -> {
            if (r.getSubmittedBy() != null) allUserIds.add(r.getSubmittedBy());
        });

        // Bulk-load all user names (1 query)
        Map<Long, String> nameMap = allUserIds.isEmpty() ? Map.of()
                : userRepository.findAllById(allUserIds).stream()
                  .collect(java.util.stream.Collectors.toMap(
                          User::getId,
                          u -> {
                              String fn = u.getFirstName() != null ? u.getFirstName() : "";
                              String ln = u.getLastName()  != null ? u.getLastName()  : "";
                              String full = (fn + " " + ln).trim();
                              return full.isEmpty() ? u.getEmail() : full;
                          }));

        // Bulk-load attachment counts (1 query)
        // Widened beyond FILE_UPLOAD. The counts feed two readers now: whether a
        // FILE_UPLOAD question is answered (its documents ARE the answer), and
        // whether a requires_evidence question of ANY type has had its
        // requirement met. Counting only FILE_UPLOAD left the second reader
        // permanently at zero, so a TEXT question marked requires_evidence
        // stayed amber however many files were attached to it.
        List<Long> fileQiIds = allQuestions.stream()
                .filter(qi -> "FILE_UPLOAD".equals(qi.getResponseType()) || qi.isRequiresEvidence())
                .map(AssessmentQuestionInstance::getId).toList();
        Map<Long, Long> attachCounts = new HashMap<>();
        if (!fileQiIds.isEmpty()) {
            documentLinkRepository.countActiveAttachmentsBulk("QUESTION_RESPONSE", fileQiIds)
                    .forEach(row -> attachCounts.put((Long) row[0], (Long) row[1]));
        }

        // Group questions by sectionInstanceId for the mapper
        Map<Long, List<AssessmentQuestionInstance>> questionsBySectionId = allQuestions.stream()
                .collect(java.util.stream.Collectors.groupingBy(AssessmentQuestionInstance::getSectionInstanceId));

        List<SectionInstanceResponse> sections = rawSections.stream()
                .map(si -> {
                    List<QuestionInstanceResponse> questions =
                            questionsBySectionId.getOrDefault(si.getId(), List.of()).stream()
                                    .map(qi -> {
                                        AssessmentResponse r = responseByQiId.get(qi.getId());

                                        List<OptionInstanceResponse> options =
                                                optionInstanceRepository
                                                        .findByQuestionInstanceIdOrderByOrderNo(qi.getId())
                                                        .stream()
                                                        .map(o -> OptionInstanceResponse.builder()
                                                                .optionInstanceId(o.getId())
                                                                .optionValue(o.getOptionValue())
                                                                .score(o.getScore())
                                                                .build())
                                                        .toList();

                                        AnswerResponse answer = null;
                                        if (r != null) {
                                            List<Long> multiIds = null;
                                            if (r.getResponseText() != null && r.getResponseText().startsWith("[")) {
                                                try {
                                                    Long[] arr = new com.fasterxml.jackson.databind.ObjectMapper()
                                                            .readValue(r.getResponseText(), Long[].class);
                                                    multiIds = Arrays.asList(arr);
                                                } catch (Exception ignored) {}
                                            }
                                            answer = AnswerResponse.builder()
                                                    .responseId(r.getId())
                                                    .responseText(multiIds != null ? null : r.getResponseText())
                                                    .selectedOptionInstanceId(r.getSelectedOptionInstanceId())
                                                    .selectedOptionInstanceIds(multiIds)
                                                    .scoreEarned(r.getScoreEarned())
                                                    .reviewerStatus(r.getReviewerStatus())
                                                    .submittedAt(r.getSubmittedAt())
                                                    .answeredBy(r.getSubmittedBy())
                                                    .answeredByName(nameMap.get(r.getSubmittedBy())) // bulk name map
                                                    .build();
                                        }

                                        // FILE_UPLOAD: a DocumentLink IS the answer — no AssessmentResponse row is written.
                                        if (answer == null && "FILE_UPLOAD".equals(qi.getResponseType())) {
                                            long docCount = attachCounts.getOrDefault(qi.getId(), 0L); // bulk count map
                                            if (docCount > 0) {
                                                answer = AnswerResponse.builder()
                                                        .responseText("[FILE_UPLOADED:" + docCount + "]")
                                                        .build();
                                            }
                                        }

                                        return QuestionInstanceResponse.builder()
                                                .questionInstanceId(qi.getId())
                                                .questionText(qi.getQuestionTextSnapshot())
                                                .responseType(qi.getResponseType())
                                                .weight(qi.getWeight())
                                                .mandatory(qi.isMandatory())
                                                .orderNo(qi.getOrderNo())
                                                // KashiGuard tag, straight off the snapshot column.
                                                .questionTag(qi.getQuestionTagSnapshot())
                                                .requiresEvidence(qi.isRequiresEvidence())
                                                .evidenceCount(attachCounts.getOrDefault(qi.getId(), 0L).intValue())
                                                .options(options)
                                                .currentResponse(answer)
                                                .assignedUserId(qi.getAssignedUserId())
                                                .assignedUserName(nameMap.get(qi.getAssignedUserId())) // bulk name map
                                                .reviewerAssignedUserId(qi.getReviewerAssignedUserId())
                                                .reviewerAssignedUserName(nameMap.get(qi.getReviewerAssignedUserId())) // bulk name map
                                                .build();
                                    })
                                    .toList();

                    return SectionInstanceResponse.builder()
                            .sectionInstanceId(si.getId())
                            .sectionName(si.getSectionNameSnapshot())
                            .sectionOrderNo(si.getSectionOrderNo())
                            .assignedUserId(si.getAssignedUserId())
                            .submittedAt(si.getSubmittedAt())
                            .submittedBy(si.getSubmittedBy())
                            .submittedByName(nameMap.get(si.getSubmittedBy())) // bulk name map
                            .reopenedAt(si.getReopenedAt())
                            .reviewerSubmittedAt(si.getReviewerSubmittedAt())
                            .reviewerReopenedAt(si.getReviewerReopenedAt())
                            .questions(questions)
                            .build();
                })
                .toList();

        return ResponseEntity.ok(ApiResponse.success(sections));
    }

    @GetMapping("/v1/assessments/{assessmentId}/my-questions")
    @Transactional(readOnly = true)
    @Operation(summary = "Contributor fetches their assigned questions")
    public ResponseEntity<ApiResponse<List<QuestionInstanceResponse>>> getMyQuestions(
            @PathVariable Long assessmentId) {

        Long userId = utilityService.getLoggedInDataContext().getId();

        List<AssessmentQuestionInstance> allMyQuestions =
                questionInstanceRepository.findByAssessmentIdAndAssignedUserIdOrderByOrderNo(assessmentId, userId);

        // ── Bulk-load all data upfront to eliminate N+1 queries ──────────────
        // FIX: userRepository.findById, sectionInstanceRepository.findById, and
        // documentLinkRepository.countActiveAttachments were each called once per
        // question inside the stream — O(N) per question. Pre-loading in bulk here.

        // Bulk-load all responses for the assessment (1 query)
        Map<Long, AssessmentResponse> myResponseByQiId = responseRepository.findByAssessmentId(assessmentId)
                .stream().collect(java.util.stream.Collectors.toMap(
                        AssessmentResponse::getQuestionInstanceId, r -> r, (a, b) -> b));

        // Collect section instance IDs and user IDs
        Set<Long> mySectionIds = allMyQuestions.stream()
                .filter(qi -> qi.getSectionInstanceId() != null)
                .map(AssessmentQuestionInstance::getSectionInstanceId)
                .collect(java.util.stream.Collectors.toSet());

        // Bulk-load section instances (1 query)
        Map<Long, AssessmentSectionInstance> mySectionMap = mySectionIds.isEmpty() ? Map.of()
                : sectionInstanceRepository.findAllById(mySectionIds).stream()
                  .collect(java.util.stream.Collectors.toMap(AssessmentSectionInstance::getId, s -> s));

        // Collect all user IDs for name resolution
        Set<Long> myUserIds = new HashSet<>();
        myResponseByQiId.values().forEach(r -> { if (r.getSubmittedBy() != null) myUserIds.add(r.getSubmittedBy()); });

        // Bulk-load user names (1 query)
        Map<Long, String> myNameMap = myUserIds.isEmpty() ? Map.of()
                : userRepository.findAllById(myUserIds).stream()
                  .collect(java.util.stream.Collectors.toMap(
                          User::getId,
                          u -> {
                              String fn = u.getFirstName() != null ? u.getFirstName() : "";
                              String ln = u.getLastName()  != null ? u.getLastName()  : "";
                              String full = (fn + " " + ln).trim();
                              return full.isEmpty() ? u.getEmail() : full;
                          }));

        // Bulk attachment counts (1 query) — same widening as above.
        List<Long> myFileQiIds = allMyQuestions.stream()
                .filter(qi -> "FILE_UPLOAD".equals(qi.getResponseType()) || qi.isRequiresEvidence())
                .map(AssessmentQuestionInstance::getId).toList();
        Map<Long, Long> myAttachCounts = new HashMap<>();
        if (!myFileQiIds.isEmpty()) {
            documentLinkRepository.countActiveAttachmentsBulk("QUESTION_RESPONSE", myFileQiIds)
                    .forEach(row -> myAttachCounts.put((Long) row[0], (Long) row[1]));
        }

        List<QuestionInstanceResponse> questions =
                allMyQuestions.stream()
                        .map(qi -> {
                            AssessmentResponse r = myResponseByQiId.get(qi.getId());
                            AnswerResponse answer = null;
                            if (r != null) {
                                List<Long> multiIds = null;
                                if (r.getResponseText() != null && r.getResponseText().startsWith("[")) {
                                    try {
                                        Long[] arr = new com.fasterxml.jackson.databind.ObjectMapper()
                                                .readValue(r.getResponseText(), Long[].class);
                                        multiIds = Arrays.asList(arr);
                                    } catch (Exception ignored) {}
                                }
                                answer = AnswerResponse.builder()
                                        .responseId(r.getId())
                                        .responseText(multiIds != null ? null : r.getResponseText())
                                        .selectedOptionInstanceId(r.getSelectedOptionInstanceId())
                                        .selectedOptionInstanceIds(multiIds)
                                        .scoreEarned(r.getScoreEarned())
                                        .reviewerStatus(r.getReviewerStatus())
                                        .answeredBy(r.getSubmittedBy())
                                        .answeredByName(myNameMap.get(r.getSubmittedBy())) // bulk name map
                                        .submittedAt(r.getSubmittedAt())
                                        .build();
                            }

                            // FILE_UPLOAD: a DocumentLink IS the answer — no AssessmentResponse row is written.
                            if (answer == null && "FILE_UPLOAD".equals(qi.getResponseType())) {
                                long docCount = myAttachCounts.getOrDefault(qi.getId(), 0L); // bulk count map
                                if (docCount > 0) {
                                    answer = AnswerResponse.builder()
                                            .responseText("[FILE_UPLOADED:" + docCount + "]")
                                            .build();
                                }
                            }

                            AssessmentSectionInstance sectionInst = qi.getSectionInstanceId() != null
                                    ? mySectionMap.get(qi.getSectionInstanceId()) // bulk section map
                                    : null;
                            String sectionName = sectionInst != null ? sectionInst.getSectionNameSnapshot() : null;
                            LocalDateTime sectionSubmittedAt = sectionInst != null ? sectionInst.getSubmittedAt() : null;

                            return QuestionInstanceResponse.builder()
                                    .questionInstanceId(qi.getId())
                                    .questionText(qi.getQuestionTextSnapshot())
                                    .responseType(qi.getResponseType())
                                    .weight(qi.getWeight())
                                    .mandatory(qi.isMandatory())
                                    .orderNo(qi.getOrderNo())
                                    // KashiGuard tag, straight off the snapshot column.
                                    .questionTag(qi.getQuestionTagSnapshot())
                                    .requiresEvidence(qi.isRequiresEvidence())
                                    .evidenceCount(myAttachCounts.getOrDefault(qi.getId(), 0L).intValue())
                                    .assignedUserId(qi.getAssignedUserId())
                                    .sectionInstanceId(qi.getSectionInstanceId())
                                    .sectionName(sectionName)
                                    .sectionSubmittedAt(sectionSubmittedAt)
                                    .currentResponse(answer)
                                    .options(optionInstanceRepository
                                            .findByQuestionInstanceIdOrderByOrderNo(qi.getId())
                                            .stream()
                                            .map(o -> OptionInstanceResponse.builder()
                                                    .optionInstanceId(o.getId())
                                                    .optionValue(o.getOptionValue())
                                                    .score(o.getScore())
                                                    .build())
                                            .toList())
                                    .build();
                        })
                        .toList();

        return ResponseEntity.ok(ApiResponse.success(questions));
    }

    // ══════════════════════════════════════════════════════════════
    // STEP-GATED ACCESS GUARD — private helper
    // ══════════════════════════════════════════════════════════════

    /**
     * Closes a contributor's sub-task on the active FILL step when they have no
     * remaining questions. Used by unassign and reassign flows.
     * Sets TaskStatus.REJECTED directly — bypasses performAction to avoid
     * step-level rejection logic (we only want to remove this sub-task from inbox).
     */
    private void closeContributorTask(Long assessmentId, Long contributorId, String reason) {
        VendorAssessment va = assessmentRepository.findById(assessmentId).orElse(null);
        if (va == null) return;
        VendorAssessmentCycle cycle = cycleRepository.findById(va.getCycleId()).orElse(null);
        if (cycle == null || cycle.getWorkflowInstanceId() == null) return;

        stepInstanceRepository
                .findByWorkflowInstanceIdOrderByCreatedAtAsc(cycle.getWorkflowInstanceId())
                .stream()
                .filter(si -> si.getSnapStepAction() == StepAction.FILL
                        && si.getStatus() == StepStatus.IN_PROGRESS)
                .findFirst()
                .ifPresent(fillStep ->
                        taskInstanceRepository.findByStepInstanceId(fillStep.getId())
                                .stream()
                                .filter(t -> contributorId.equals(t.getAssignedUserId())
                                        && (t.getStatus() == TaskStatus.PENDING
                                        || t.getStatus() == TaskStatus.IN_PROGRESS))
                                .forEach(t -> {
                                    t.setStatus(TaskStatus.REJECTED);
                                    t.setActedAt(LocalDateTime.now());
                                    t.setRemarks(reason);
                                    taskInstanceRepository.save(t);
                                    log.info("[CONTRIBUTOR-TASK] Closed | contributorId={} | taskId={} | reason={}",
                                            contributorId, t.getId(), reason);
                                })
                );
    }

    /**
     * Asserts that the current user has an active (PENDING or IN_PROGRESS) task
     * associated with the workflow instance that drives this assessment.
     */
    private void assertUserHasActiveTask(VendorAssessment assessment, Long userId, String action) {
        User currentUser = utilityService.getLoggedInDataContext();
        boolean isSystemUser = currentUser.getRoles().stream()
                .anyMatch(r -> r.getSide() == com.kashi.grc.usermanagement.domain.RoleSide.SYSTEM);
        if (isSystemUser) {
            log.debug("[ASSESSMENT-GUARD] System user — skipping task guard | userId={} | assessmentId={}",
                    userId, assessment.getId());
            return;
        }

        VendorAssessmentCycle cycle = cycleRepository.findById(assessment.getCycleId()).orElse(null);
        if (cycle == null || cycle.getWorkflowInstanceId() == null) {
            log.debug("[ASSESSMENT-GUARD] No workflow instance linked for assessmentId={} — skipping task guard",
                    assessment.getId());
            return;
        }

        Long workflowInstanceId = cycle.getWorkflowInstanceId();

        // FIX: single JOIN query replaces 2 findByStatus calls + N stepInstance.findById calls.
        // taskInstanceRepository.existsByUserIdAndWorkflowInstanceIdAndStatusIn() does one
        // EXISTS subquery with a JOIN on step_instances — O(1) regardless of task count.
        boolean hasActiveTask = taskInstanceRepository.existsByUserIdAndWorkflowInstanceIdAndStatusIn(
                userId, workflowInstanceId, List.of(TaskStatus.PENDING, TaskStatus.IN_PROGRESS));

        if (!hasActiveTask) {
            if (hasOpenActionItemForAssessment(userId, assessment.getId(), assessment.getTenantId())) {
                log.info("[ASSESSMENT-GUARD] Open obligation bypass | userId={} | assessmentId={} | action='{}'",
                        userId, assessment.getId(), action);
                return;
            }

            log.warn("[ASSESSMENT-GUARD] Access denied | userId={} | assessmentId={} | " +
                            "workflowInstanceId={} | action='{}' — no active task or open obligation",
                    userId, assessment.getId(), workflowInstanceId, action);
            throw new BusinessException("ACCESS_DENIED",
                    "You do not have an active task or open obligation for this assessment.",
                    HttpStatus.FORBIDDEN);
        }

        log.debug("[ASSESSMENT-GUARD] Access granted | userId={} | assessmentId={} | action='{}'",
                userId, assessment.getId(), action);
    }

    /**
     * Checks if userId has any open action item that relates to this assessment.
     */
    private boolean hasOpenActionItemForAssessment(Long userId, Long assessmentId, Long tenantId) {
        boolean directMatch = !actionItemRepository.findAll(
                ActionItemSpecification.forTenant(tenantId)
                        .and(ActionItemSpecification.assignedTo(userId))
                        .and(ActionItemSpecification.forEntity(
                                ActionItem.EntityType.ASSESSMENT, assessmentId))
                        .and(ActionItemSpecification.open())
        ).isEmpty();

        if (directMatch) return true;

        return actionItemRepository.findAll(
                ActionItemSpecification.forTenant(tenantId)
                        .and(ActionItemSpecification.assignedTo(userId))
                        .and(ActionItemSpecification.withEntityType(ActionItem.EntityType.QUESTION_RESPONSE))
                        .and(ActionItemSpecification.open())
        ).stream().anyMatch(ai ->
                questionInstanceRepository.findById(ai.getEntityId())
                        .map(qi -> assessmentId.equals(qi.getAssessmentId()))
                        .orElse(false)
        );
    }

    /**
     * Read-only access guard — allows any user who has EVER had a task
     * on this workflow instance, regardless of task status.
     */
    private void assertUserHasParticipated(VendorAssessment assessment, Long userId, String action) {
        User currentUser = utilityService.getLoggedInDataContext();
        boolean isSystemUser = currentUser.getRoles().stream()
                .anyMatch(r -> r.getSide() == com.kashi.grc.usermanagement.domain.RoleSide.SYSTEM);
        if (isSystemUser) return;

        boolean isOrgUser = currentUser.getRoles().stream()
                .anyMatch(r -> r.getSide() == com.kashi.grc.usermanagement.domain.RoleSide.ORGANIZATION);
        if (isOrgUser) return;

        VendorAssessmentCycle cycle = cycleRepository.findById(assessment.getCycleId()).orElse(null);
        if (cycle == null || cycle.getWorkflowInstanceId() == null) return;

        Long workflowInstanceId = cycle.getWorkflowInstanceId();

        // FIX: single JOIN query replaces findByAssignedUserId + N stepInstance.findById calls.
        // existsByUserIdAndWorkflowInstanceId does one EXISTS subquery — O(1).
        boolean hasParticipated = taskInstanceRepository.existsByUserIdAndWorkflowInstanceId(
                userId, workflowInstanceId);

        // Contributors are assigned via action items (not workflow tasks).
        // If the user has any CONTRIBUTOR_ASSIGNMENT action item on this assessment,
        // grant read access so they can view the assessment detail page.
        if (!hasParticipated) {
            hasParticipated = actionItemRepository.existsByAssignedToAndAssessmentId(userId, assessment.getId());
        }

        if (!hasParticipated) {
            log.warn("[ASSESSMENT-GUARD] Read access denied | userId={} | assessmentId={} | action='{}'",
                    userId, assessment.getId(), action);
            throw new BusinessException("ACCESS_DENIED",
                    "You do not have access to this assessment.",
                    HttpStatus.FORBIDDEN);
        }

        log.debug("[ASSESSMENT-GUARD] Read access granted | userId={} | assessmentId={}",
                userId, assessment.getId());
    }

    // ── Template Selection — GET candidates ───────────────────────────────────

    /**
     * Who may see and choose the assessment template for a vendor workflow.
     * Organisation side only: this is the buyer's decision, never the vendor's.
     */
    private void requireTemplateSelection() {
        if (permissionGate.isPlatform()) return;
        permissionGate.require("vendor.template_selection");
        if (!permissionGate.has("SIDE_ORGANIZATION")) {
            throw new BusinessException("ACCESS_DENIED",
                    "Only the organisation can choose the assessment template.",
                    HttpStatus.FORBIDDEN);
        }
    }

    /**
     * Returns the pending template selection for a workflow instance.
     * Called by the "Select Assessment Template" task page on load.
     *
     * Access: organisation-side holders of vendor.template_selection — vendor-side users never see this step.
     *
     * Response includes:
     *   - riskTierLabel   — LOW / MEDIUM / HIGH / CRITICAL
     *   - alreadySelected — true if QUEUE step pre-filled a single candidate
     *   - candidates      — [{templateId, name, version, status}]
     *   - selectedTemplateId — null until selection made (or pre-filled for single candidate)
     */
    @GetMapping("/v1/assessments/template-selection")
    @Operation(summary = "Get pending template candidates for a workflow instance (vendor.template_selection)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getTemplateSelection(
            @RequestParam Long workflowInstanceId) {

        User currentUser = utilityService.getLoggedInDataContext();

        // ── Permission guard (was: role names ORG_ADMIN / ORG_OWNER) ─────────
        // vendor.template_selection is the permission the vendor workflow
        // actions (Start / Restart workflow) are already gated on, so the
        // people who start the workflow are the people who pick its template.
        // A renamed or new organisation role works once it holds the grant.
        requireTemplateSelection();

        VendorTemplateSelection selection = templateSelectionRepository
                .findByWorkflowInstanceId(workflowInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "TemplateSelection (workflowInstanceId)", workflowInstanceId));

        // Parse candidate IDs and hydrate template names
        List<Long> candidateIds;
        try {
            candidateIds = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(selection.getCandidateTemplateIds(),
                            new com.fasterxml.jackson.core.type.TypeReference<List<Long>>() {});
        } catch (Exception e) {
            throw new BusinessException("INTERNAL_ERROR",
                    "Could not parse candidate template IDs", HttpStatus.INTERNAL_SERVER_ERROR);
        }

        List<Map<String, Object>> candidates = candidateIds.stream().map(tid -> {
            var tpl = templateRepository.findById(tid).orElse(null);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("templateId", tid);
            m.put("name",       tpl != null ? tpl.getName()    : "Unknown");
            m.put("version",    tpl != null ? tpl.getVersion() : 1);
            m.put("status",     tpl != null ? tpl.getStatus()  : "UNKNOWN");
            return m;
        }).toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workflowInstanceId",  workflowInstanceId);
        body.put("riskTierLabel",       selection.getRiskTierLabel());
        body.put("alreadySelected",     selection.getSelectedTemplateId() != null);
        body.put("selectedTemplateId",  selection.getSelectedTemplateId());
        body.put("candidates",          candidates);

        return ResponseEntity.ok(ApiResponse.success(body));
    }

    // ── Template Selection — POST selection ───────────────────────────────────

    /**
     * ORG_ADMIN / ORG_OWNER submits their template choice.
     * Saves the selection, then completes the QUEUE_ASSESSMENT_CANDIDATES SYSTEM step
     * and advances the workflow — EXECUTE_ASSESSMENT fires on the next step.
     *
     * Body: { workflowInstanceId, selectedTemplateId }
     *
     * Access: organisation-side holders of vendor.template_selection.
     */
    @PostMapping("/v1/assessments/template-selection/select")
    @Transactional
    @Operation(summary = "Submit the chosen assessment template (vendor.template_selection)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> selectTemplate(
            @RequestBody Map<String, Object> req) {

        Long userId = utilityService.getLoggedInDataContext().getId();
        User currentUser = utilityService.getLoggedInDataContext();

        // ── Permission guard (was: role names ORG_ADMIN / ORG_OWNER) ─────────
        // vendor.template_selection is the permission the vendor workflow
        // actions (Start / Restart workflow) are already gated on, so the
        // people who start the workflow are the people who pick its template.
        // A renamed or new organisation role works once it holds the grant.
        requireTemplateSelection();

        // Missing / non-numeric ids were a 500 (test report F-02); now 422.
        Long workflowInstanceId = com.kashi.grc.common.util.RequestBodies.requireLong(req, "workflowInstanceId");
        Long selectedTemplateId = com.kashi.grc.common.util.RequestBodies.requireLong(req, "selectedTemplateId");

        VendorTemplateSelection selection = templateSelectionRepository
                .findByWorkflowInstanceId(workflowInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "TemplateSelection (workflowInstanceId)", workflowInstanceId));

        // ── Validate chosen templateId is one of the candidates ───────────────
        List<Long> candidateIds;
        try {
            candidateIds = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(selection.getCandidateTemplateIds(),
                            new com.fasterxml.jackson.core.type.TypeReference<List<Long>>() {});
        } catch (Exception e) {
            throw new BusinessException("INTERNAL_ERROR",
                    "Could not parse candidate template IDs", HttpStatus.INTERNAL_SERVER_ERROR);
        }
        if (!candidateIds.contains(selectedTemplateId)) {
            throw new BusinessException("INVALID_SELECTION",
                    "The chosen templateId is not in the candidate list for this workflow.",
                    HttpStatus.BAD_REQUEST);
        }

        // ── Persist selection ─────────────────────────────────────────────────
        selection.setSelectedTemplateId(selectedTemplateId);
        selection.setSelectedByUserId(userId);
        selection.setSelectedAt(LocalDateTime.now());
        templateSelectionRepository.save(selection);

        // ── Complete the QUEUE_ASSESSMENT_CANDIDATES SYSTEM step and advance ──
        // The step stayed IN_PROGRESS (returned false) while waiting for this choice.
        // Now that selectedTemplateId is set, completing it triggers EXECUTE_ASSESSMENT
        // on the next step, which reads selectedTemplateId and instantiates the snapshot.
        workflowEngineService.completeSystemStepAndAdvance(
                selection.getStepInstanceId(),
                userId,
                "Template selected by ORG_ADMIN/ORG_OWNER: templateId=" + selectedTemplateId
        );

        log.info("[TEMPLATE-SELECTION] Selected templateId={} | workflowInstanceId={} | by userId={}",
                selectedTemplateId, workflowInstanceId, userId);

        Map<String, Object> responseBody = new LinkedHashMap<>();
        responseBody.put("selectedTemplateId", selectedTemplateId);
        responseBody.put("workflowInstanceId", workflowInstanceId);
        responseBody.put("message", "Template selected — workflow advancing to assessment execution");
        return ResponseEntity.ok(ApiResponse.success(responseBody));
    }
}