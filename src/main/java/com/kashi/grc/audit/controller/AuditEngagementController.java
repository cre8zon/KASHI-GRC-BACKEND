package com.kashi.grc.audit.controller;

import com.kashi.grc.audit.domain.*;
import com.kashi.grc.audit.dto.request.*;
import com.kashi.grc.audit.dto.response.*;
import com.kashi.grc.audit.repository.*;
import com.kashi.grc.audit.service.AuditEngagementService;
import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.dto.PaginatedResponse;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.repository.DbRepository;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.workflow.domain.TaskInstance;
import com.kashi.grc.workflow.dto.request.StartWorkflowRequest;
import com.kashi.grc.workflow.dto.request.TaskActionRequest;
import com.kashi.grc.workflow.dto.response.WorkflowHistoryResponse;
import com.kashi.grc.workflow.enums.ActionType;
import com.kashi.grc.workflow.enums.TaskRole;
import com.kashi.grc.workflow.enums.TaskStatus;
import com.kashi.grc.workflow.repository.StepInstanceRepository;
import com.kashi.grc.workflow.repository.TaskInstanceRepository;
import com.kashi.grc.workflow.service.WorkflowEngineService;
import com.kashi.grc.audit.domain.AuditFinding;
import com.kashi.grc.audit.repository.AuditFindingRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;

/**
 * AuditEngagementController — /v1/audit/**
 *
 * Handles org-level execution: projects, project-template planning, and engagements.
 *
 * ── RESPONSIBILITIES ─────────────────────────────────────────────────────────
 *
 *   Projects (org-scoped):
 *     POST /projects            → org creates own tenant-scoped project
 *     GET  /projects            → org sees global (tenantId=null) + own projects
 *     GET  /projects/{id}       → project detail + snapshot if started
 *
 *   Project-Template planning:
 *     GET/POST/DELETE /projects/{id}/templates
 *       → org adds/removes published templates to their project plan
 *       → also works for global projects (org adopts a Platform Admin project)
 *     POST /projects/{id}/templates/{id}/start
 *       → triggers AuditEngagementService.create()
 *       → ensureProjectInstance() snapshots the project (once per project)
 *       → snapshotTemplate() creates 100% isolated engagement instances
 *
 *   Engagements (execution layer):
 *     POST /engagements         → direct engagement creation (without plan)
 *     GET  /engagements         → list with filters
 *     GET  /engagements/{id}    → detail + project snapshot
 *     PATCH /engagements/{id}/status
 *
 *   Sections & Controls (instance layer — read/write after snapshot):
 *     GET/PUT/POST on /engagements/{id}/sections/**
 *     GET/PUT     on /engagements/{id}/controls/**
 *
 * ── LIBRARY CRUD IS IN AuditLibraryController ────────────────────────────────
 *   Controls, sections, templates, global projects → /v1/audit/library/**
 *   CSV import → /v1/audit/library/templates/import
 *
 * ── ISOLATION CONTRACT ────────────────────────────────────────────────────────
 *   After snapshotTemplate() + ensureProjectInstance() fire:
 *     AuditProjectInstance              ← frozen project metadata
 *     AuditEngagementTemplateInstance   ← frozen template
 *     AuditSectionInstance tree         ← frozen sections
 *     AuditControlInstance              ← frozen controls
 *   ZERO FK between instance tables and library tables. Library edits
 *   never affect running engagements.
 */
@Slf4j
@RestController
@RequestMapping("/v1/audit")
@Tag(name = "Audit Management", description = "Org projects, engagement lifecycle, section and control execution")
@RequiredArgsConstructor
public class AuditEngagementController {

    private final AuditEngagementService                service;
    private final AuditProjectRepository                projectRepository;
    private final com.kashi.grc.evidence.repository.EvidenceLinkRepository evidenceLinkRepository;
    private final AuditPolicyInstanceControlMappingRepository policyInstanceControlMappingRepository;
    private final AuditControlInstanceTestMappingRepository controlInstanceTestMappingRepository;
    private final com.kashi.grc.audit.service.AuditAssignableUsersService assignableUsersService;
    private final com.fasterxml.jackson.databind.ObjectMapper controlFlagsMapper; // Spring-configured (JSR-310 enabled) — injected via @RequiredArgsConstructor
    private final AuditProjectTemplateRepository        projectTemplateRepository;
    private final AuditProjectInstanceRepository        projectInstanceRepository;
    private final AuditEngagementRepository             engagementRepository;
    private final com.kashi.grc.audit.service.AuditTestRunService testRunService;
    private final com.kashi.grc.audit.service.AuditScopeService auditScopeService;
    private final com.kashi.grc.usermanagement.repository.UserTenantMembershipRepository membershipRepository;
    private final AuditSectionInstanceRepository        sectionInstanceRepository;
    private final AuditControlInstanceRepository        controlInstanceRepository;
    private final com.kashi.grc.actionitem.repository.ActionItemRepository actionItemRepository;
    private final com.kashi.grc.document.repository.DocumentLinkRepository documentLinkRepository;
    private final com.kashi.grc.usermanagement.repository.UserRepository   delegationUserRepository;
    private final com.kashi.grc.audit.service.ControlAccessGuard controlAccessGuard;
    private final AuditFindingRepository                findingRepository;
    private final AuditTemplateRepository               templateRepository;
    private final DbRepository                          dbRepository;
    private final UtilityService                        utilityService;
    private final WorkflowEngineService                 workflowEngineService;
    private final com.kashi.grc.usermanagement.repository.RoleRepository roleRepository;
    private final TaskInstanceRepository                taskInstanceRepository;
    private final StepInstanceRepository                stepInstanceRepository;
    private final com.kashi.grc.workflow.repository.WorkflowInstanceRepository instanceRepository;
    private final com.kashi.grc.workflow.repository.WorkflowRepository workflowRepository;
    private final AuditProjectTenantAccessRepository projectTenantAccessRepository;
    private final com.kashi.grc.workflow.service.WorkflowAccessService workflowAccessService;
    private final com.kashi.grc.common.security.PermissionGate permissionGate;

    // ══════════════════════════════════════════════════════════════════════════
    // PROJECTS — org-scoped creation, global + own visibility
    // ══════════════════════════════════════════════════════════════════════════

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/projects")
    @Operation(summary = "Create an org-scoped audit project — tenantId = caller's tenant")
    public ResponseEntity<ApiResponse<Map<String, Object>>> createProject(
            @Valid @RequestBody AuditProjectRequest req) {

        var ctx = utilityService.getLoggedInDataContext();
        // Platform Admin (System user) creates GLOBAL projects (tenantId=null) —
        // visible to all orgs and selectable when creating a project instance.
        // Org users create tenant-scoped projects (tenantId = their tenant).
        Long tenantId = utilityService.isSystemUser() ? null : ctx.getTenantId();

        // Use MAX on ref to get a globally unique sequence — avoids collisions from count-based approach
        int year = LocalDateTime.now().getYear();
        String prefix = "PROJ-" + year + "-";
        long seq = projectRepository.findAll().stream()
                .map(p -> p.getProjectRef())
                .filter(r -> r != null && r.startsWith(prefix))
                .mapToLong(r -> { try { return Long.parseLong(r.substring(prefix.length())); } catch (Exception e) { return 0L; } })
                .max().orElse(0L) + 1;
        String ref = String.format("PROJ-%d-%04d", year, seq);

        AuditProject project = AuditProject.builder()
                .projectRef(ref)
                .tenantId(tenantId)
                .name(req.getName())
                .description(req.getDescription())
                .ownerId(req.getOwnerId() != null ? req.getOwnerId() : ctx.getId())
                .createdBy(ctx.getId())
                .plannedStart(req.getPlannedStart())
                .plannedEnd(req.getPlannedEnd())
                .status(AuditProject.Status.PLANNING)
                .publishStatus(AuditProject.PublishStatus.DRAFT)
                .visibility(AuditProject.Visibility.GLOBAL)
                .build();

        projectRepository.save(project);
        log.info("[AUDIT] Org project created | ref={} | tenantId={}", ref, tenantId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id",         project.getId());
        result.put("projectRef", ref);
        result.put("global",     false);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(result));
    }

    @GetMapping("/projects")
    @Operation(summary = "List projects — org users see only PUBLISHED+visible ones; system sees all")
    public ResponseEntity<ApiResponse<PaginatedResponse<Map<String, Object>>>> listProjects(
            @RequestParam Map<String, String> allParams) {

        boolean isSystem = utilityService.isSystemUser();
        var ctx          = utilityService.getLoggedInDataContext();
        Long tenantId    = ctx.getTenantId();

        // Org-side: projects this tenant has SPECIFIC access to
        final List<Long> specificProjectIds;
        if (isSystem) {
            specificProjectIds = List.of();
        } else {
            List<Long> ids = List.of();
            try {
                ids = projectTenantAccessRepository.findByTenantId(tenantId)
                        .stream().map(AuditProjectTenantAccess::getProjectId).toList();
            } catch (Exception e) {
                log.warn("[AUDIT] Could not load specific project access for tenant={}: {}", tenantId, e.getMessage());
            }
            specificProjectIds = ids;
        }

        return ResponseEntity.ok(ApiResponse.success(dbRepository.findAll(
                AuditProject.class,
                utilityService.getpageDetails(allParams),
                (cb, root) -> {
                    var preds = new ArrayList<jakarta.persistence.criteria.Predicate>();
                    if (!isSystem) {
                        // Org users: PUBLISHED only
                        preds.add(cb.equal(root.get("publishStatus"),
                                AuditProject.PublishStatus.PUBLISHED));
                        // Tenant ownership: global (null) OR own tenant OR
                        // SPECIFIC project from another tenant where this tenant has been granted access
                        var ownershipPred = cb.or(
                                cb.isNull(root.get("tenantId")),           // platform-owned global
                                cb.equal(root.get("tenantId"), tenantId)   // own tenant projects
                        );
                        if (!specificProjectIds.isEmpty()) {
                            // Also include SPECIFIC projects from any tenant where access was granted
                            ownershipPred = cb.or(ownershipPred,
                                    root.get("id").in(specificProjectIds));
                        }
                        preds.add(ownershipPred);
                        // Visibility: GLOBAL or (SPECIFIC and this tenant has access)
                        var visibilityPred = cb.equal(root.get("visibility"),
                                AuditProject.Visibility.GLOBAL);
                        if (!specificProjectIds.isEmpty()) {
                            visibilityPred = cb.or(visibilityPred,
                                    cb.and(
                                            cb.equal(root.get("visibility"), AuditProject.Visibility.SPECIFIC),
                                            root.get("id").in(specificProjectIds)
                                    ));
                        }
                        preds.add(visibilityPred);
                    } else {
                        // System: honour explicit status/visibility filters if provided
                        if (allParams.containsKey("publishStatus"))
                            preds.add(cb.equal(root.get("publishStatus"),
                                    AuditProject.PublishStatus.valueOf(allParams.get("publishStatus").toUpperCase())));
                        if (allParams.containsKey("visibility"))
                            preds.add(cb.equal(root.get("visibility"),
                                    AuditProject.Visibility.valueOf(allParams.get("visibility").toUpperCase())));
                    }
                    if (allParams.containsKey("status"))
                        preds.add(cb.equal(root.get("status"),
                                AuditProject.Status.valueOf(allParams.get("status").toUpperCase())));
                    return preds;
                },
                (cb, root) -> Map.of(
                        "name",      root.get("name"),
                        "status",    root.get("status"),
                        "createdAt", root.get("createdAt")
                ),
                p -> toProjectMap(p)
        )));
    }

    @GetMapping("/projects/{projectId}")
    @Operation(summary = "Get project detail")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getProject(
            @PathVariable Long projectId) {

        boolean isSystem = utilityService.isSystemUser();
        var ctx          = utilityService.getLoggedInDataContext();

        AuditProject project = projectRepository.findById(projectId)
                .filter(p -> isSystem || p.getTenantId() == null
                        || p.getTenantId().equals(ctx.getTenantId()))
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId));

        Map<String, Object> result = toProjectMap(project);

        // Include tenant access list for SPECIFIC visibility
        if (project.getVisibility() == AuditProject.Visibility.SPECIFIC) {
            result.put("allowedTenantIds",
                    projectTenantAccessRepository.findByProjectId(projectId)
                            .stream().map(a -> a.getTenantId()).toList());
        }

        // Multiple instances per project are valid (annual runs etc.) — show the most recent one.
        projectInstanceRepository.findByOriginalProjectId(projectId).stream()
                .filter(i -> ctx.getTenantId().equals(i.getTenantId()))
                .max(Comparator.comparing(AuditProjectInstance::getCreatedAt))
                .ifPresent(inst -> {
                    Map<String, Object> snapshot = new LinkedHashMap<>();
                    snapshot.put("id",                  inst.getId());
                    snapshot.put("projectNameSnapshot",  inst.getProjectNameSnapshot());
                    snapshot.put("projectRefSnapshot",   inst.getProjectRefSnapshot());
                    snapshot.put("statusAtSnapshot",     inst.getStatusAtSnapshot());
                    snapshot.put("plannedTemplateCount", inst.getPlannedTemplateCount());
                    snapshot.put("snapshottedAt",        inst.getSnapshottedAt());
                    result.put("instance", snapshot);
                });

        return ResponseEntity.ok(ApiResponse.success(result));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PUBLISH / UNPUBLISH project
    // ─────────────────────────────────────────────────────────────────────────

    @PostMapping("/projects/{projectId}/publish")
    @Operation(summary = "Publish a library project — makes it visible to orgs per visibility rules")
    public ResponseEntity<ApiResponse<Map<String, Object>>> publishProject(@PathVariable Long projectId) {
        AuditProject project = projectRepository.findById(projectId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId));
        requireOwnedProject(project);
        project.setPublishStatus(AuditProject.PublishStatus.PUBLISHED);
        projectRepository.save(project);
        log.info("[AUDIT-PROJECT] Published | id={}", projectId);
        return ResponseEntity.ok(ApiResponse.success(Map.of("id", projectId, "publishStatus", "PUBLISHED")));
    }

    @PostMapping("/projects/{projectId}/unpublish")
    @Operation(summary = "Unpublish a library project — hides from org LOOKUP")
    public ResponseEntity<ApiResponse<Map<String, Object>>> unpublishProject(@PathVariable Long projectId) {
        AuditProject project = projectRepository.findById(projectId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId));
        requireOwnedProject(project);
        project.setPublishStatus(AuditProject.PublishStatus.DRAFT);
        projectRepository.save(project);
        log.info("[AUDIT-PROJECT] Unpublished | id={}", projectId);
        return ResponseEntity.ok(ApiResponse.success(Map.of("id", projectId, "publishStatus", "DRAFT")));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // VISIBILITY + TENANT ACCESS
    // ─────────────────────────────────────────────────────────────────────────

    @PatchMapping("/projects/{projectId}/visibility")
    @Operation(summary = "Set project visibility (GLOBAL/PLATFORM/SPECIFIC)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setVisibility(
            @PathVariable Long projectId,
            @RequestBody Map<String, String> body) {
        AuditProject project = projectRepository.findById(projectId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId));
        requireOwnedProject(project);
        // Missing or unknown visibility was a 500 (test report F-02); now 422.
        AuditProject.Visibility vis = com.kashi.grc.common.util.RequestBodies.requireEnum(
                body == null ? null : body.get("visibility"), AuditProject.Visibility.class, "visibility");
        project.setVisibility(vis);
        projectRepository.save(project);
        log.info("[AUDIT-PROJECT] Visibility set | id={} | visibility={}", projectId, vis);
        return ResponseEntity.ok(ApiResponse.success(Map.of("id", projectId, "visibility", vis)));
    }

    @GetMapping("/projects/{projectId}/tenant-access")
    @Operation(summary = "List tenants with SPECIFIC access to this project")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> listTenantAccess(
            @PathVariable Long projectId) {
        // Was unguarded: any tenant could list which tenants hold access to any
        // project. Same ownership rule as changing it.
        AuditProject owned = projectRepository.findById(projectId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId));
        requireOwnedProject(owned);
        return ResponseEntity.ok(ApiResponse.success(
                projectTenantAccessRepository.findByProjectId(projectId).stream()
                        .map(a -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("id",        a.getId());
                            m.put("tenantId",  a.getTenantId());
                            m.put("grantedBy", a.getGrantedBy());
                            m.put("createdAt", a.getCreatedAt());
                            return m;
                        }).toList()));
    }

    @PostMapping("/projects/{projectId}/tenant-access/{tenantId}")
    @Operation(summary = "Grant SPECIFIC access to a tenant")
    public ResponseEntity<ApiResponse<Map<String, Object>>> grantTenantAccess(
            @PathVariable Long projectId, @PathVariable Long tenantId) {
        var ctx = utilityService.getLoggedInDataContext();

        // Deciding which tenants may see a programme is a platform decision. With
        // no check here, any org admin could grant THEMSELVES access to any global
        // programme, or grant a competitor access to one of theirs.
        requireOwnedProject(projectRepository.findById(projectId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId)));

        if (projectTenantAccessRepository.existsByProjectIdAndTenantId(projectId, tenantId)) {
            return ResponseEntity.ok(ApiResponse.success(Map.of("alreadyGranted", true)));
        }
        var access = projectTenantAccessRepository.save(
                AuditProjectTenantAccess.builder()
                        .projectId(projectId).tenantId(tenantId).grantedBy(ctx.getId())
                        .build());
        log.info("[AUDIT-PROJECT] Tenant access granted | projectId={} tenantId={}", projectId, tenantId);
        return ResponseEntity.ok(ApiResponse.success(Map.of("id", access.getId(), "tenantId", tenantId)));
    }

    @DeleteMapping("/projects/{projectId}/tenant-access/{tenantId}")
    @Operation(summary = "Revoke SPECIFIC access from a tenant")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revokeTenantAccess(
            @PathVariable Long projectId, @PathVariable Long tenantId) {
        projectTenantAccessRepository.deleteByProjectIdAndTenantId(projectId, tenantId);
        log.info("[AUDIT-PROJECT] Tenant access revoked | projectId={} tenantId={}", projectId, tenantId);
        return ResponseEntity.ok(ApiResponse.success(Map.of("projectId", projectId, "tenantId", tenantId, "revoked", true)));
    }

    // ══════════════════════════════════════════════════════════════════════
    // OWNERSHIP GUARDS
    //
    // These handlers loaded by raw path id and wrote. AuditEngagement extends
    // TenantAwareEntity and AuditProject is global-or-tenant, but neither was
    // checked, so an id was the only thing standing between a caller and another
    // company's engagement — or the global project catalogue.
    // ══════════════════════════════════════════════════════════════════════

    /** Engagement must belong to the caller's tenant, and be within a guest's scope. */
    private void requireOwnedEngagement(AuditEngagement e) {
        var ctx = utilityService.getLoggedInDataContext();
        if (!Objects.equals(e.getTenantId(), ctx.getTenantId())) {
            log.warn("[AUDIT-ENGAGEMENT] Refused cross-tenant write | engagementId={} owner={} caller={}",
                    e.getId(), e.getTenantId(), ctx.getTenantId());

            // Name the owning tenant IF — and only if — this caller already holds a
            // usable membership there. An external auditor opening their own task
            // from a link that lost the tenant is the common case, and without this
            // the frontend has to guess: search the inbox, or ask them to pick from
            // their client list. Gated on membership so it discloses nothing to
            // someone who could not have switched there anyway.
            Map<String, Object> hint = membershipRepository
                    .findByUserIdAndTenantId(ctx.getId(), e.getTenantId())
                    .filter(m -> m.isUsable())
                    .<Map<String, Object>>map(m -> Map.of(
                            "tenantId", e.getTenantId(),
                            "switchable", true))
                    .orElse(null);

            throw new BusinessException("ENGAGEMENT_ACCESS_DENIED",
                    "You can only modify engagements belonging to your organisation",
                    HttpStatus.FORBIDDEN, hint);
        }
        // An external auditor is legitimately inside this tenant, so the check
        // above passes for every engagement in it — only the scope narrows them
        // to the ones they are staffed on.
        auditScopeService.requireEngagementVisible(e.getId());
    }

    /** Global projects (tenantId null) are platform-owned and read-only to tenants. */
    private void requireOwnedProject(AuditProject p) {
        if (utilityService.isSystemUser()) return;
        Long caller = utilityService.getLoggedInDataContext().getTenantId();
        if (Objects.equals(p.getTenantId(), caller)) return;

        log.warn("[AUDIT-PROJECT] Refused write | projectId={} owner={} caller={}",
                p.getId(), p.getTenantId(), caller);
        throw new BusinessException("PROJECT_ACCESS_DENIED",
                p.getTenantId() == null
                        ? "This programme belongs to the global catalogue and cannot be modified"
                        : "You can only modify programmes belonging to your organisation",
                HttpStatus.FORBIDDEN);
    }

    /** Null-tolerant response map — Map.of throws on null VALUES. See
     *  AuditPolicyController.responseMap for the failure this prevents. */
    private static Map<String, Object> responseMap(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    /** Shared project → map helper used by listProjects + getProject */
    private Map<String, Object> toProjectMap(AuditProject p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id",            p.getId());
        m.put("projectRef",    p.getProjectRef());
        m.put("name",          p.getName());
        m.put("description",   p.getDescription());
        m.put("status",        p.getStatus());
        m.put("publishStatus", p.getPublishStatus());
        m.put("visibility",    p.getVisibility());
        m.put("ownerId",       p.getOwnerId());
        m.put("tenantId",      p.getTenantId());
        m.put("global",        p.getTenantId() == null);
        m.put("plannedStart",  p.getPlannedStart());
        m.put("plannedEnd",    p.getPlannedEnd());
        m.put("createdAt",     p.getCreatedAt());
        m.put("workflowInstanceId", p.getWorkflowInstanceId());
        return m;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // HISTORY — proxies to workflow instance history for this project
    // Frontend HistoryTab calls GET {apiBasePath}/{id}/history
    // Mirrors IssueController.getHistory() — covers all AUDIT_PROJECT workflow
    // instances (normally just one, but future re-runs are supported).
    // ─────────────────────────────────────────────────────────────────────────

    @GetMapping("/projects/{id}/history")
    @Operation(summary = "Full chronological history for a project's workflow")
    public ResponseEntity<ApiResponse<List<WorkflowHistoryResponse>>> getProjectHistory(
            @PathVariable Long id) {
        var ctx = utilityService.getLoggedInDataContext();
        List<com.kashi.grc.workflow.domain.WorkflowInstance> instances =
                instanceRepository.findByTenantIdAndEntityTypeAndEntityId(
                        ctx.getTenantId(), "AUDIT_PROJECT", id);
        if (instances.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(List.of()));
        }
        // BATCHED — same fix as getProjectInstanceHistory above (was one
        // getFullHistory() call, and one query, per workflow instance).
        List<Long> instanceIds = instances.stream()
                .map(com.kashi.grc.workflow.domain.WorkflowInstance::getId)
                .toList();
        List<WorkflowHistoryResponse> allHistory =
                workflowEngineService.getFullHistoryForInstances(instanceIds);
        return ResponseEntity.ok(ApiResponse.success(allHistory));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // PROJECT INSTANCES — running instances of a library AuditProject.
    //
    // Mirrors the AuditTemplate (library) ↔ AuditEngagement (instance) split:
    //   AuditProject         (library — name, owner, planned templates; lives
    //                          in Audit Library, unaffected by this section)
    //   AuditProjectInstance (instance — THIS is what /module/audit_project
    //                          lists/details. One row per "Create" below.)
    //
    // POST creates the instance AND, in the same call, cascades all planned
    // templates into AuditEngagement rows (projectInstanceId = this instance,
    // NO workflow-14) and starts ONE workflow-16 instance
    // (entityType=AUDIT_PROJECT, entityId=instance.id).
    // ══════════════════════════════════════════════════════════════════════════

    @GetMapping("/project-instances")
    @Operation(summary = "List running project instances for this tenant")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> listProjectInstances(
            @RequestParam(required = false) Integer skip,
            @RequestParam(required = false) Integer take) {
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();

        // NOTE ON WHY THIS IS OPTIONAL, NOT THE DEFAULT: this was the only
        // list endpoint in the app with no skip/take at all — genuinely
        // unbounded, returns every project instance for the tenant. Making
        // pagination the DEFAULT (even a generous cap) would silently
        // return fewer rows than before for any caller not yet passing
        // skip/take — which looks like missing data, not a performance fix,
        // to a frontend that isn't expecting it. So: unspecified skip/take
        // preserves the exact old (slow but complete) behavior; passing them
        // is the actual fix, and needs a frontend change to call it that way.
        List<AuditProjectInstance> instances = (skip != null && take != null)
                ? projectInstanceRepository.findByTenantIdOrderByIdDesc(
                tenantId, org.springframework.data.domain.PageRequest.of(skip / Math.max(take, 1), take))
                : projectInstanceRepository.findByTenantIdOrderByIdDesc(tenantId);

        // Bulk-load workflow statuses to avoid N+1 per instance
        Set<Long> wfIds = instances.stream()
                .map(AuditProjectInstance::getWorkflowInstanceId)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        Map<Long, com.kashi.grc.workflow.domain.WorkflowInstance> wfMap = instanceRepository.findAllById(wfIds)
                .stream().collect(java.util.stream.Collectors.toMap(
                        com.kashi.grc.workflow.domain.WorkflowInstance::getId, wi -> wi));

        return ResponseEntity.ok(ApiResponse.success(
                instances.stream()
                        .map(inst -> toProjectInstanceMap(inst, wfMap))
                        .toList()));
    }

    @GetMapping("/project-instances/{id}")
    @Operation(summary = "Get a running project instance — includes workflowInstanceId")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getProjectInstance(@PathVariable Long id) {
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();

        AuditProjectInstance inst = projectInstanceRepository.findByTenantIdAndId(tenantId, id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProjectInstance", id));

        return ResponseEntity.ok(ApiResponse.success(toProjectInstanceMap(inst)));
    }

    @GetMapping("/project-instances/{id}/history")
    @Operation(summary = "Full chronological history for a project instance's workflow")
    public ResponseEntity<ApiResponse<List<WorkflowHistoryResponse>>> getProjectInstanceHistory(
            @PathVariable Long id) {
        var ctx = utilityService.getLoggedInDataContext();
        List<com.kashi.grc.workflow.domain.WorkflowInstance> instances =
                instanceRepository.findByTenantIdAndEntityTypeAndEntityId(
                        ctx.getTenantId(), "AUDIT_PROJECT", id);
        if (instances.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(List.of()));
        }
        // BATCHED (was one getFullHistory() call — and therefore one query —
        // PER workflow instance under this project). Also now a true merged
        // chronological timeline across all instances (ordered by
        // performedAt globally), rather than per-instance blocks
        // concatenated in id order — closer to what "full chronological
        // history for a project" actually implies when engagements run in
        // parallel.
        List<Long> instanceIds = instances.stream()
                .map(com.kashi.grc.workflow.domain.WorkflowInstance::getId)
                .toList();
        List<WorkflowHistoryResponse> allHistory =
                workflowEngineService.getFullHistoryForInstances(instanceIds);
        return ResponseEntity.ok(ApiResponse.success(allHistory));
    }

    @GetMapping("/project-instances/{id}/report-data")
    @Operation(summary = "Aggregated programme report data — control stats + findings across all engagements under this project instance")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getProjectInstanceReportData(
            @PathVariable Long id) {
        var ctx = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditProjectInstance inst = projectInstanceRepository.findByTenantIdAndId(tenantId, id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProjectInstance", id));

        List<AuditEngagement> engagements = engagementRepository.findByProjectInstanceId(id);

        // BATCHED (was 2 queries PER engagement — controls + findings — inside
        // the loop below; a project with 20 engagements meant 40 round trips
        // for one report load). Now: 2 queries total, grouped in memory.
        List<Long> engagementIds = engagements.stream().map(AuditEngagement::getId).toList();
        Map<Long, List<AuditControlInstance>> controlsByEngagementId = engagementIds.isEmpty()
                ? Map.of()
                : controlInstanceRepository.findByEngagementIdIn(engagementIds).stream()
                  .collect(java.util.stream.Collectors.groupingBy(AuditControlInstance::getEngagementId));
        Map<Long, List<AuditFinding>> findingsByEngagementId = engagementIds.isEmpty()
                ? Map.of()
                : findingRepository.findByEngagementIdInAndTenantId(engagementIds, tenantId).stream()
                  .collect(java.util.stream.Collectors.groupingBy(AuditFinding::getEngagementId));

        long programTotalControls  = 0;
        long programEffective      = 0;
        long programPartiallyEff   = 0;
        long programIneffective    = 0;
        long programNotTested      = 0;
        long programTotalFindings  = 0;
        long programCriticalFind   = 0;
        long programHighFind       = 0;
        long programMediumFind     = 0;
        long programLowFind        = 0;
        long programOpenFind       = 0;

        List<Map<String, Object>> engBreakdown = new ArrayList<>();

        for (AuditEngagement eng : engagements) {
            List<AuditControlInstance> controls = controlsByEngagementId.getOrDefault(eng.getId(), List.of());

            long total       = controls.size();
            long effective   = controls.stream().filter(c -> AuditControlInstance.TestResult.EFFECTIVE           == c.getTestResult()).count();
            long partiallyEff= controls.stream().filter(c -> AuditControlInstance.TestResult.PARTIALLY_EFFECTIVE == c.getTestResult()).count();
            long ineffective = controls.stream().filter(c -> AuditControlInstance.TestResult.INEFFECTIVE         == c.getTestResult()).count();
            long notTested   = controls.stream().filter(c -> c.getTestResult() == null
                    || AuditControlInstance.TestResult.NOT_TESTED == c.getTestResult()).count();
            double passRate  = total > 0 ? Math.round((effective * 10000.0) / total) / 100.0 : 0.0;

            List<AuditFinding> findings = findingsByEngagementId.getOrDefault(eng.getId(), List.of());
            long critical = findings.stream().filter(f -> AuditFinding.Severity.CRITICAL == f.getSeverity()).count();
            long high     = findings.stream().filter(f -> AuditFinding.Severity.HIGH     == f.getSeverity()).count();
            long medium   = findings.stream().filter(f -> AuditFinding.Severity.MEDIUM   == f.getSeverity()).count();
            long low      = findings.stream().filter(f -> AuditFinding.Severity.LOW      == f.getSeverity()).count();
            long open     = findings.stream().filter(f ->
                    AuditFinding.Status.OPEN == f.getStatus() || AuditFinding.Status.IN_REMEDIATION == f.getStatus()).count();

            // Per-control detail for the controls table
            List<Map<String, Object>> controlRows = controls.stream().map(c -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id",             c.getId());
                row.put("controlRef",     c.getControlCodeSnapshot());
                row.put("name",           c.getControlNameSnapshot());
                row.put("frameworkRef",   c.getFrameworkRefSnapshot());
                row.put("testResult",     c.getTestResult() != null ? c.getTestResult().name() : "NOT_TESTED");
                row.put("testNotes",      c.getTestNotes());
                row.put("sectionPath",    c.getSectionPath());
                return row;
            }).toList();

            // Per-finding detail
            List<Map<String, Object>> findingRows = findings.stream().map(f -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id",          f.getId());
                row.put("title",       f.getTitle());
                row.put("severity",    f.getSeverity() != null ? f.getSeverity().name() : null);
                row.put("status",      f.getStatus() != null ? f.getStatus().name() : null);
                row.put("description", f.getDescription());
                row.put("remediation", f.getRemediationPlan());
                return row;
            }).toList();

            programTotalControls += total;
            programEffective     += effective;
            programPartiallyEff  += partiallyEff;
            programIneffective   += ineffective;
            programNotTested     += notTested;
            programTotalFindings += findings.size();
            programCriticalFind  += critical;
            programHighFind      += high;
            programMediumFind    += medium;
            programLowFind       += low;
            programOpenFind      += open;

            Map<String, Object> engRow = new LinkedHashMap<>();
            engRow.put("engagementId",      eng.getId());
            engRow.put("engagementRef",     eng.getEngagementRef());
            engRow.put("name",              eng.getName());
            engRow.put("frameworkRef",      eng.getFrameworkRef());
            engRow.put("auditType",         eng.getAuditType() != null ? eng.getAuditType().name() : null);
            engRow.put("status",            eng.getStatus() != null ? eng.getStatus().name() : null);
            engRow.put("plannedStart",      eng.getPlannedStart());
            engRow.put("plannedEnd",        eng.getPlannedEnd());
            engRow.put("leadAuditorId",     eng.getLeadAuditorId());
            engRow.put("totalControls",     total);
            engRow.put("effective",         effective);
            engRow.put("partiallyEffective",partiallyEff);
            engRow.put("ineffective",       ineffective);
            engRow.put("notTested",         notTested);
            engRow.put("passRatePct",       passRate);
            engRow.put("totalFindings",     findings.size());
            engRow.put("criticalFindings",  critical);
            engRow.put("highFindings",      high);
            engRow.put("mediumFindings",    medium);
            engRow.put("lowFindings",       low);
            engRow.put("openFindings",      open);
            engRow.put("controls",          controlRows);
            engRow.put("findings",          findingRows);
            engBreakdown.add(engRow);
        }

        double programPassRate = programTotalControls > 0
                ? Math.round((programEffective * 10000.0) / programTotalControls) / 100.0 : 0.0;

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("instanceId",           inst.getId());
        report.put("instanceRef",          inst.getInstanceRef());
        report.put("projectRef",           inst.getProjectRefSnapshot());
        report.put("projectName",          inst.getProjectNameSnapshot());
        report.put("description",          inst.getDescriptionSnapshot());
        report.put("status",               inst.getStatus());
        report.put("ownerId",              inst.getOwnerIdSnapshot());
        report.put("plannedStart",         inst.getPlannedStartSnapshot());
        report.put("plannedEnd",           inst.getPlannedEndSnapshot());
        report.put("workflowInstanceId",   inst.getWorkflowInstanceId());
        report.put("engagementCount",      engagements.size());
        report.put("totalControls",        programTotalControls);
        report.put("effectiveControls",    programEffective);
        report.put("partiallyEffective",   programPartiallyEff);
        report.put("ineffectiveControls",  programIneffective);
        report.put("notTestedControls",    programNotTested);
        report.put("passRatePct",          programPassRate);
        report.put("totalFindings",        programTotalFindings);
        report.put("criticalFindings",     programCriticalFind);
        report.put("highFindings",         programHighFind);
        report.put("mediumFindings",       programMediumFind);
        report.put("lowFindings",          programLowFind);
        report.put("openFindings",         programOpenFind);
        report.put("engagements",          engBreakdown);
        report.put("generatedAt",          LocalDateTime.now().toString());

        return ResponseEntity.ok(ApiResponse.success(report));
    }



    // ─────────────────────────────────────────────────────────────────────────
    // CREATE / START — cascades ALL planned templates of the selected library
    // AuditProject into engagement instances (sections/controls/tests/policies,
    // same as templates/{id}/start) WITHOUT starting per-engagement workflow-14
    // instances, then starts ONE workflow-16 instance
    // (entityType=AUDIT_PROJECT, entityId=instance.id) that governs the entire
    // programme. Steps 2/3/5/7 fan out per-engagement via compound tasks
    // (see AuditProjectEngagementItemRegistrar).
    // ─────────────────────────────────────────────────────────────────────────

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/project-instances")
    @Operation(summary = "Create a project instance from a library AuditProject — cascades engagements and starts workflow 16 for the whole programme")
    public ResponseEntity<ApiResponse<Map<String, Object>>> createProjectInstance(
            @RequestBody Map<String, Object> body) {

        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        if (body.get("originalProjectId") == null) {
            throw new BusinessException("MISSING_PROJECT_ID", "originalProjectId is required");
        }
        Long originalProjectId = Long.parseLong(body.get("originalProjectId").toString());

        AuditProject project = projectRepository.findById(originalProjectId)
                .filter(p -> utilityService.isSystemUser() || p.getTenantId() == null
                        || p.getTenantId().equals(tenantId))
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", originalProjectId));

        // NOTE: multiple instances of the same library project are allowed —
        // e.g. "SOC2 Programme" run for 2026, then again for 2027. Each call
        // creates an independent AuditProjectInstance + cascaded engagements +
        // its own workflow-16 instance.

        // ── Org-supplied instance parameters ────────────────────────────────
        // The library AuditProject may be GLOBAL (tenantId=null, created by
        // Platform Admin) — its ownerId/plannedStart/plannedEnd are generic
        // template values, NOT meaningful for any specific org's run. Each
        // org instantiating it supplies their OWN owner + dates here, rather
        // than snapshotting the library project's (possibly empty) values.
        if (body.get("ownerId") == null) {
            throw new BusinessException("MISSING_OWNER", "ownerId is required");
        }
        if (body.get("plannedStart") == null || body.get("plannedEnd") == null) {
            throw new BusinessException("MISSING_DATES", "plannedStart and plannedEnd are required");
        }
        Long instanceOwnerId = Long.parseLong(body.get("ownerId").toString());
        java.time.LocalDate instancePlannedStart = java.time.LocalDate.parse(body.get("plannedStart").toString());
        java.time.LocalDate instancePlannedEnd   = java.time.LocalDate.parse(body.get("plannedEnd").toString());

        // Audit period (optional) — applied to every engagement of this run, so
        // all of a programme's engagements test the same period. Validated here,
        // before any write, with the same rule as a single engagement.
        AuditEngagement.AuditKind runAuditKind = blank(body.get("auditKind")) ? null
                : AuditEngagement.AuditKind.valueOf(body.get("auditKind").toString().trim().toUpperCase());
        java.time.LocalDate runPeriodStart = blank(body.get("periodStart")) ? null
                : java.time.LocalDate.parse(body.get("periodStart").toString().substring(0, 10));
        java.time.LocalDate runPeriodEnd = blank(body.get("periodEnd")) ? null
                : java.time.LocalDate.parse(body.get("periodEnd").toString().substring(0, 10));
        if (runAuditKind == AuditEngagement.AuditKind.POINT_IN_TIME) runPeriodStart = null;
        AuditEngagementService.validatePeriod(runAuditKind, runPeriodStart, runPeriodEnd);

        // ── VALIDATE ALL INPUTS BEFORE ANY DB WRITES ─────────────────────────
        // Critical: validate workflow + templates BEFORE saving the instance row,
        // so a failed validation doesn't leave an orphaned AuditProjectInstance.

        List<AuditProjectTemplate> planned = projectTemplateRepository
                .findByProjectIdOrderByOrderNoAsc(originalProjectId);

        if (planned.isEmpty()) {
            throw new BusinessException("NO_TEMPLATES_PLANNED",
                    "Add at least one template to the project plan (in Audit Library) before starting it");
        }

        // Resolve workflow BEFORE any saves — fail fast if no active AUDIT_PROJECT workflow
        Long workflowId = null;
        if (body.get("workflowId") != null) {
            workflowId = Long.parseLong(body.get("workflowId").toString());
        }
        if (workflowId == null) {
            workflowId = workflowRepositoryFindDefault();
        }
        final Long resolvedWorkflowId = workflowId;

        // Generate unique instance ref: PROJ-2026-0001-RUN-N
        long runSeq = projectInstanceRepository.countByOriginalProjectIdAndTenantId(originalProjectId, tenantId) + 1;
        String instanceRef = project.getProjectRef() + "-RUN-" + runSeq;

        // ── 1. Create the project instance (snapshot) ──────────────────────────
        AuditProjectInstance inst = projectInstanceRepository.save(
                AuditProjectInstance.builder()
                        .originalProjectId(project.getId())
                        .tenantId(tenantId)
                        .instanceRef(instanceRef)
                        .projectNameSnapshot(project.getName())
                        .projectRefSnapshot(project.getProjectRef())
                        .descriptionSnapshot(project.getDescription())
                        .ownerIdSnapshot(instanceOwnerId)
                        .plannedStartSnapshot(instancePlannedStart)
                        .plannedEndSnapshot(instancePlannedEnd)
                        .statusAtSnapshot(project.getStatus() != null ? project.getStatus().name() : "PLANNING")
                        .plannedTemplateCount(planned.size())
                        .snapshottedAt(LocalDateTime.now())
                        .snapshottedBy(ctx.getId())
                        .status("PLANNING")
                        .build());

        // ── 2. Cascade-create an engagement instance per planned template ──────
        // Mirrors startEngagementFromPlan() but with startWorkflow=false — no
        // workflow-14 instance per engagement, since workflow 16 governs all.
        //
        // BATCHED template lookup — was one templateRepository.findById() per
        // planned template in the loop below.
        List<Long> plannedTemplateIds = planned.stream()
                .map(AuditProjectTemplate::getTemplateId).toList();
        Map<Long, AuditTemplate> plannedTemplateMap = templateRepository.findAllById(plannedTemplateIds)
                .stream().collect(java.util.stream.Collectors.toMap(AuditTemplate::getId, t -> t));

        List<Long> createdEngagementIds = new ArrayList<>();
        for (AuditProjectTemplate pt : planned) {
            AuditTemplate template = plannedTemplateMap.get(pt.getTemplateId());
            if (template == null) {
                throw new ResourceNotFoundException("AuditTemplate", pt.getTemplateId());
            }

            AuditEngagementRequest engReq = new AuditEngagementRequest();
            engReq.setProjectId(originalProjectId);
            engReq.setProjectInstanceId(inst.getId()); // pre-pass instance id — bypasses findByOriginalProjectId in service
            engReq.setTemplateId(pt.getTemplateId());
            engReq.setName(project.getName() + " — " + template.getName());
            engReq.setFrameworkRef(template.getFrameworkRef());
            engReq.setAuditType(template.getAuditType());
            engReq.setOwnerId(instanceOwnerId);
            engReq.setPlannedStart(instancePlannedStart);
            engReq.setPlannedEnd(instancePlannedEnd);
            engReq.setAuditKind(runAuditKind);
            engReq.setPeriodStart(runPeriodStart);
            engReq.setPeriodEnd(runPeriodEnd);

            AuditEngagementResponse engagement = service.create(engReq, ctx.getId(), tenantId, false);

            // NOTE: no need to re-link projectInstanceId here — service.create()
            // already sets and saves it internally when engReq.projectInstanceId
            // is populated (see the "Fast path" branch in
            // AuditEngagementService.create()). The re-fetch+re-set+re-save that
            // used to happen here was setting the exact same value a second time.

            pt.setEngagementId(engagement.getId());
            projectTemplateRepository.save(pt);
            createdEngagementIds.add(engagement.getId());

            log.info("[AUDIT-PROJECT-INSTANCE] Cascaded engagement | instanceId={} templateId={} → engagementId={}",
                    inst.getId(), pt.getTemplateId(), engagement.getId());
        }

        // ── 3. Start workflow ONCE for the whole project instance ──────────────
        StartWorkflowRequest wfReq = new StartWorkflowRequest();
        wfReq.setWorkflowId(resolvedWorkflowId);
        wfReq.setEntityType("AUDIT_PROJECT");
        wfReq.setEntityId(inst.getId());
        wfReq.setPriority("MEDIUM");
        if (inst.getPlannedEndSnapshot() != null) {
            wfReq.setDueDate(inst.getPlannedEndSnapshot().atStartOfDay());
        }

        var wf = workflowEngineService.startWorkflow(wfReq, tenantId, ctx.getId());
        inst.setWorkflowInstanceId(wf.getId());
        inst.setStatus("IN_PROGRESS");
        projectInstanceRepository.save(inst);

        log.info("[AUDIT-PROJECT-INSTANCE] Started | instanceId={} | originalProjectId={} | engagements={} | workflowInstanceId={}",
                inst.getId(), originalProjectId, createdEngagementIds, wf.getId());

        Map<String, Object> result = toProjectInstanceMap(inst);
        result.put("engagementIds", createdEngagementIds);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(result));
    }

    /**
     * Resolves the default AUDIT_PROJECT workflow ID by entityType + active flag,
     * mirroring the "AUDIT_ENGAGEMENT_<type>" convention in
     * AuditEngagementService.startWorkflowIfConfigured() — avoids hardcoding id=16.
     */
    private Long workflowRepositoryFindDefault() {
        return workflowRepository
                .findByTenantIdIsNullAndEntityTypeAndIsActiveTrue("AUDIT_PROJECT")
                .stream().findFirst()
                .map(com.kashi.grc.workflow.domain.Workflow::getId)
                .orElseThrow(() -> new BusinessException("NO_PROJECT_WORKFLOW",
                        "No active workflow with entityType=AUDIT_PROJECT found. " +
                                "Either pass workflowId explicitly or activate workflow id=16."));
    }

    private Map<String, Object> toProjectInstanceMap(AuditProjectInstance inst) {
        // Single-fetch fallback for getProjectInstance (single entity endpoint)
        Map<Long, com.kashi.grc.workflow.domain.WorkflowInstance> wfMap = new HashMap<>();
        if (inst.getWorkflowInstanceId() != null) {
            instanceRepository.findById(inst.getWorkflowInstanceId())
                    .ifPresent(wi -> wfMap.put(wi.getId(), wi));
        }
        return toProjectInstanceMap(inst, wfMap);
    }

    private Map<String, Object> toProjectInstanceMap(
            AuditProjectInstance inst,
            Map<Long, com.kashi.grc.workflow.domain.WorkflowInstance> wfMap) {

        // Derive status from the actual workflow instance — inst.status is hardcoded
        // to IN_PROGRESS at creation and never updated automatically.
        String derivedStatus = inst.getStatus() != null ? inst.getStatus() : "IN_PROGRESS";
        if (inst.getWorkflowInstanceId() != null) {
            var wi = wfMap.get(inst.getWorkflowInstanceId());
            if (wi != null) {
                derivedStatus = switch (wi.getStatus()) {
                    case COMPLETED -> "COMPLETED";
                    case ON_HOLD   -> "ON_HOLD";
                    case CANCELLED -> "CANCELLED";
                    case PENDING   -> "PENDING";
                    default        -> derivedStatus;
                };
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id",                  inst.getId());
        m.put("instanceRef",         inst.getInstanceRef());
        m.put("projectRef",          inst.getProjectRefSnapshot());
        m.put("name",                inst.getProjectNameSnapshot());
        m.put("description",         inst.getDescriptionSnapshot());
        m.put("status",              derivedStatus);
        m.put("ownerId",             inst.getOwnerIdSnapshot());
        m.put("plannedStart",        inst.getPlannedStartSnapshot());
        m.put("plannedEnd",          inst.getPlannedEndSnapshot());
        m.put("originalProjectId",   inst.getOriginalProjectId());
        m.put("plannedTemplateCount",inst.getPlannedTemplateCount());
        m.put("workflowInstanceId",  inst.getWorkflowInstanceId());
        m.put("createdAt",           inst.getCreatedAt());
        // ── Step 11: Cross-Framework Consolidation ────────────────────────────
        m.put("crossFrameworkNotes", inst.getCrossFrameworkNotes());
        m.put("programmeRisk",       inst.getProgrammeRisk());
        // ── Step 12: Management Response ──────────────────────────────────────
        m.put("managementResponse",   inst.getManagementResponse());
        m.put("acceptanceOfFindings", inst.getAcceptanceOfFindings());
        m.put("correctiveActions",    inst.getCorrectiveActions());
        m.put("committedClosureDate", inst.getCommittedClosureDate());
        // ── Step 13: Executive Sign-off ───────────────────────────────────────
        m.put("executiveSignOff",    inst.getExecutiveSignOff());
        m.put("programmeOutcome",    inst.getProgrammeOutcome());
        m.put("closureStatement",    inst.getClosureStatement());
        m.put("nextAuditDue",        inst.getNextAuditDue());
        m.put("signedOffBy",         inst.getSignedOffBy());
        m.put("signedOffAt",         inst.getSignedOffAt());
        return m;
    }

    //
    // Works for both org-scoped and global projects — org can adopt a global
    // project by adding templates to it via their project detail page.
    // ══════════════════════════════════════════════════════════════════════════

    @GetMapping("/projects/{projectId}/templates")
    @Operation(summary = "List templates planned for a project — library references, not instances")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> listProjectTemplates(
            @PathVariable Long projectId) {

        boolean isSystem = utilityService.isSystemUser();
        var ctx          = utilityService.getLoggedInDataContext();

        projectRepository.findById(projectId)
                .filter(p -> isSystem || p.getTenantId() == null
                        || p.getTenantId().equals(ctx.getTenantId()))
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId));

        List<AuditProjectTemplate> planned = projectTemplateRepository.findByProjectIdOrderByOrderNoAsc(projectId);

        // BATCHED — was one templateRepository.findById() per row.
        List<Long> templateIds = planned.stream().map(AuditProjectTemplate::getTemplateId).toList();
        Map<Long, AuditTemplate> templatesById = templateIds.isEmpty() ? Map.of()
                : templateRepository.findAllById(templateIds).stream()
                  .collect(java.util.stream.Collectors.toMap(AuditTemplate::getId, t -> t));

        List<Map<String, Object>> result =
                planned.stream().map(pt -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id",           pt.getId());
                    row.put("projectId",    pt.getProjectId());
                    row.put("templateId",   pt.getTemplateId());
                    row.put("orderNo",      pt.getOrderNo());
                    row.put("note",         pt.getNote());
                    row.put("engagementId", pt.getEngagementId());
                    row.put("started",      pt.getEngagementId() != null);
                    AuditTemplate t = templatesById.get(pt.getTemplateId());
                    if (t != null) {
                        row.put("templateName",      t.getName());
                        row.put("templateStatus",    t.getStatus());
                        row.put("templateFramework", t.getFrameworkRef());
                        row.put("templateAuditType", t.getAuditType());
                        row.put("templateVersion",   t.getVersion());
                    }
                    return row;
                }).toList();

        return ResponseEntity.ok(ApiResponse.success(result));
    }

    @PostMapping("/projects/{projectId}/templates/{templateId}")
    @Operation(summary = "Add a PUBLISHED template to a project plan")
    public ResponseEntity<ApiResponse<Map<String, Object>>> addTemplateToProject(
            @PathVariable Long projectId,
            @PathVariable Long templateId,
            @RequestParam(required = false) String  note,
            @RequestParam(required = false) Integer orderNo) {

        boolean isSystem = utilityService.isSystemUser();
        var ctx          = utilityService.getLoggedInDataContext();

        // Test report F-03: a vendor user got 200 here. Changing a programme's
        // plan is programme management, so it needs the permission the
        // "New project" action is gated on, and the programme must be the
        // caller's own (a global catalogue programme is shared by every org).
        permissionGate.require("audit:project:create", "AUDIT_CREATE");
        requireOwnedProject(projectRepository.findById(projectId)
                .filter(p -> isSystem || p.getTenantId() == null
                        || p.getTenantId().equals(ctx.getTenantId()))
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId)));

        AuditTemplate template = templateRepository.findById(templateId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditTemplate", templateId));

        if (!"PUBLISHED".equals(template.getStatus()))
            throw new BusinessException("TEMPLATE_NOT_PUBLISHED",
                    "Only published templates can be added to a project plan");

        if (projectTemplateRepository.existsByProjectIdAndTemplateId(projectId, templateId))
            throw new BusinessException("TEMPLATE_ALREADY_PLANNED",
                    "Template is already in this project's plan");

        int nextOrder = orderNo != null ? orderNo :
                projectTemplateRepository.findByProjectIdOrderByOrderNoAsc(projectId).size();

        AuditProjectTemplate pt = projectTemplateRepository.save(
                AuditProjectTemplate.builder()
                        .projectId(projectId)
                        .templateId(templateId)
                        .orderNo(nextOrder)
                        .note(note)
                        .build()
        );

        log.info("[AUDIT] Template → project plan | projectId={} templateId={}", projectId, templateId);
        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "id",         pt.getId(),
                "projectId",  projectId,
                "templateId", templateId,
                "orderNo",    nextOrder,
                "note",       note != null ? note : "",
                "started",    false
        )));
    }

    @DeleteMapping("/projects/{projectId}/templates/{templateId}")
    @Operation(summary = "Remove a planned template — only if not yet started")
    public ResponseEntity<ApiResponse<Map<String, Object>>> removeTemplateFromProject(
            @PathVariable Long projectId,
            @PathVariable Long templateId) {

        boolean isSystem = utilityService.isSystemUser();
        var ctx          = utilityService.getLoggedInDataContext();

        permissionGate.require("audit:project:create", "AUDIT_CREATE");
        requireOwnedProject(projectRepository.findById(projectId)
                .filter(p -> isSystem || p.getTenantId() == null
                        || p.getTenantId().equals(ctx.getTenantId()))
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId)));

        AuditProjectTemplate pt = projectTemplateRepository
                .findByProjectIdAndTemplateId(projectId, templateId)
                .orElseThrow(() -> new BusinessException("PLAN_NOT_FOUND",
                        "Template is not in this project's plan"));

        if (pt.getEngagementId() != null)
            throw new BusinessException("PLAN_ALREADY_STARTED",
                    "Cannot remove a template plan that has already been started. " +
                            "Engagement id=" + pt.getEngagementId() + " continues independently.");

        projectTemplateRepository.deleteByProjectIdAndTemplateId(projectId, templateId);
        log.info("[AUDIT] Template ← project plan removed | projectId={} templateId={}",
                projectId, templateId);
        return ResponseEntity.ok(ApiResponse.success(
                Map.of("projectId", projectId, "templateId", templateId, "removed", true)));
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/projects/{projectId}/templates/{templateId}/start")
    @Operation(summary = "Start engagement from a planned template — snapshots project + template into isolated instances")
    public ResponseEntity<ApiResponse<AuditEngagementResponse>> startEngagementFromPlan(
            @PathVariable Long projectId,
            @PathVariable Long templateId,
            @Valid @RequestBody AuditEngagementRequest req) {

        boolean isSystem = utilityService.isSystemUser();
        var ctx          = utilityService.getLoggedInDataContext();

        // Starting a plan creates an engagement — same permission as creating one.
        permissionGate.require("audit:engagement:create", "AUDIT_CREATE");
        projectRepository.findById(projectId)
                .filter(p -> isSystem || p.getTenantId() == null
                        || p.getTenantId().equals(ctx.getTenantId()))
                .orElseThrow(() -> new ResourceNotFoundException("AuditProject", projectId));

        AuditProjectTemplate pt = projectTemplateRepository
                .findByProjectIdAndTemplateId(projectId, templateId)
                .orElseThrow(() -> new BusinessException("PLAN_NOT_FOUND",
                        "Template " + templateId + " is not in project " + projectId + "'s plan"));

        if (pt.getEngagementId() != null)
            throw new BusinessException("PLAN_ALREADY_STARTED",
                    "This plan has already been started. Engagement id=" + pt.getEngagementId());

        // Lock projectId and templateId — cannot be overridden by request body
        req.setProjectId(projectId);
        req.setTemplateId(templateId);

        // create() → ensureProjectInstance() (snapshot project once)
        //           + snapshotTemplate() (snapshot template per engagement)
        //           → 100% isolated instances
        AuditEngagementResponse engagement = service.create(req, ctx.getId(), ctx.getTenantId());

        // Mark plan as started — prevents double-start
        pt.setEngagementId(engagement.getId());
        projectTemplateRepository.save(pt);

        log.info("[AUDIT] Plan started | projectId={} templateId={} → engagementId={}",
                projectId, templateId, engagement.getId());

        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(engagement));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ENGAGEMENTS
    // ══════════════════════════════════════════════════════════════════════════

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/engagements")
    @Operation(summary = "Create engagement directly — use /projects/{id}/templates/{id}/start for planned flow")
    public ResponseEntity<ApiResponse<AuditEngagementResponse>> createEngagement(
            @Valid @RequestBody AuditEngagementRequest req) {
        // Same gate as starting a planned template — the two routes create the
        // same thing, and this one had no check at all.
        permissionGate.require("audit:engagement:create", "AUDIT_CREATE");
        var ctx = utilityService.getLoggedInDataContext();
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success(service.create(req, ctx.getId(), ctx.getTenantId())));
    }

    // One read-only transaction for the whole request. open-in-view is off, so
    // without it every repository call below opened and committed its own
    // transaction — ~4 database round trips per query (~150 ms each to Aiven).
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    @GetMapping("/engagements")
    @Operation(summary = "List engagements — filterable by projectId, status, auditType")
    public ResponseEntity<?> listEngagements(
            @RequestParam Map<String, String> allParams) {

        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();

        // ── Fast path: projectInstanceId filter → return full entity via repository ──
        // The ProjectEngagementsTab needs ALL entity fields (leadAuditorId, auditeeAssignedUserId
        // etc.) to drive assignment UI. The generic mapper below only includes a curated
        // subset. Using the repository directly avoids hardcoding field lists here.
        if (allParams.containsKey("projectInstanceId")) {
            Long projectInstanceId = Long.parseLong(allParams.get("projectInstanceId"));
            var visibleIds = auditScopeService.visibleEngagementIds(
                    utilityService.getLoggedInDataContext().getId(), tenantId);
            List<AuditEngagement> engs = engagementRepository.findByProjectInstanceId(projectInstanceId)
                    .stream()
                    .filter(e -> e.getTenantId().equals(tenantId))
                    // The project fast path bypasses the criteria query entirely,
                    // so it needs the same rule applied here.
                    .filter(e -> visibleIds == null || visibleIds.contains(e.getId()))
                    .toList();
            var pd = new com.kashi.grc.common.dto.PageDetails();
            pd.setTake(engs.size() > 0 ? engs.size() : 100);
            pd.setSkip(0L);
            return ResponseEntity.ok(ApiResponse.success(
                    new PaginatedResponse<>(engs, engs.size(), pd)));
        }

        return ResponseEntity.ok(ApiResponse.success(dbRepository.findAll(
                AuditEngagement.class,
                utilityService.getpageDetails(allParams),
                (cb, root) -> {
                    var preds = new ArrayList<jakarta.persistence.criteria.Predicate>();
                    preds.add(cb.equal(root.get("tenantId"), tenantId));

                    // External auditors see ONLY the engagements they are staffed
                    // on. Tenant scope alone showed them every engagement in the
                    // client, including internal audits and other firms' work.
                    // Null for HOME members, so the client's own staff are
                    // unaffected and their query is unchanged.
                    var visibleIds = auditScopeService.visibleEngagementIds(
                            utilityService.getLoggedInDataContext().getId(), tenantId);
                    if (visibleIds != null) {
                        // Empty set = a guest with no assignments yet. An empty IN
                        // list is invalid SQL, so match nothing explicitly rather
                        // than drop the predicate and show everything.
                        preds.add(visibleIds.isEmpty()
                                ? cb.disjunction()
                                : root.get("id").in(visibleIds));
                    }
                    if (allParams.containsKey("projectId"))
                        preds.add(cb.equal(root.get("projectId"),
                                Long.parseLong(allParams.get("projectId"))));
                    if (allParams.containsKey("projectInstanceId"))
                        preds.add(cb.equal(root.get("projectInstanceId"),
                                Long.parseLong(allParams.get("projectInstanceId"))));
                    else if (!allParams.containsKey("projectId"))
                        // Default list (no project filter): exclude project-governed engagements
                        // so the SOC2 list only shows standalone engagements, not ones created
                        // under an Audit Project Instance (which have their own Engagements tab).
                        preds.add(cb.isNull(root.get("projectInstanceId")));
                    if (allParams.containsKey("status"))
                        preds.add(cb.equal(root.get("status"),
                                AuditEngagement.Status.valueOf(allParams.get("status").toUpperCase())));
                    if (allParams.containsKey("auditType"))
                        preds.add(cb.equal(root.get("auditType"),
                                AuditTemplate.AuditType.valueOf(allParams.get("auditType").toUpperCase())));
                    // frameworkRef scopes the SHARED engagement list to one framework
                    // (e.g. ISO27001) so a tenant reaching this page via a framework-
                    // specific nav row sees only that framework's engagements.
                    if (allParams.containsKey("frameworkRef")
                            && !allParams.get("frameworkRef").isBlank())
                        preds.add(cb.equal(root.get("frameworkRef"), allParams.get("frameworkRef")));
                    return preds;
                },
                (cb, root) -> Map.of(
                        "name",        root.get("name"),
                        "status",      root.get("status"),
                        "auditType",   root.get("auditType"),
                        "frameworkRef",root.get("frameworkRef"),
                        "createdAt",   root.get("createdAt")
                ),
                e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id",                 e.getId());
                    m.put("engagementRef",      e.getEngagementRef());
                    m.put("projectId",          e.getProjectId());
                    m.put("projectInstanceId",  e.getProjectInstanceId());
                    m.put("name",               e.getName());
                    m.put("auditType",          e.getAuditType());
                    m.put("status",             e.getStatus());
                    m.put("frameworkRef",       e.getFrameworkRef() != null ? e.getFrameworkRef() : "");
                    // Planned window + lead auditor — needed by the list's START/END/
                    // LEAD AUDITOR columns (previously omitted, so they showed '—').
                    m.put("plannedStart",       e.getPlannedStart());
                    m.put("plannedEnd",         e.getPlannedEnd());
                    m.put("leadAuditorId",      e.getLeadAuditorId());
                    m.put("leadAuditeeId",      e.getLeadAuditeeId());
                    m.put("ownerId",            e.getOwnerId());
                    m.put("totalControls",      e.getTotalControls());
                    m.put("testedControls",     e.getTestedControls());
                    m.put("openFindingCount",   e.getOpenFindingCount());
                    m.put("workflowInstanceId", e.getWorkflowInstanceId());
                    m.put("createdAt",          e.getCreatedAt());
                    m.put("listScreenKey",      e.getListScreenKey());
                    return m;
                }
        )));
    }

    @PatchMapping("/engagements/{id}")
    @Operation(summary = "Partial update — inline field edits from UniversalModulePage overview tab")
    public ResponseEntity<ApiResponse<Void>> patchEngagement(
            @PathVariable Long id,
            @RequestBody Map<String, Object> fields) {

        AuditEngagement e = engagementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));
        requireOwnedEngagement(e);

        // Only allow patching these safe mutable fields — ignore anything else
        if (fields.containsKey("name"))         e.setName((String) fields.get("name"));
        if (fields.containsKey("description"))  e.setDescription((String) fields.get("description"));
        if (fields.containsKey("frameworkRef")) e.setFrameworkRef((String) fields.get("frameworkRef"));
        if (fields.containsKey("leadAuditorId"))
            e.setLeadAuditorId(fields.get("leadAuditorId") != null
                    ? Long.parseLong(fields.get("leadAuditorId").toString()) : null);
        if (fields.containsKey("ownerId"))
            e.setOwnerId(fields.get("ownerId") != null
                    ? Long.parseLong(fields.get("ownerId").toString()) : null);
        // Same owner rule as create — checked against the values AFTER this
        // patch, so changing the lead auditor onto the owner is caught too.
        if (fields.containsKey("ownerId") || fields.containsKey("leadAuditorId"))
            service.requireEligibleOwner(e.getOwnerId(), e.getLeadAuditorId(), e.getTenantId());
        // Lead auditee was missing from this whitelist, so editing it inline on
        // the overview was silently ignored — and engagements created before the
        // create() fix (lead_auditee_id NULL) had no way to get one.
        Long previousLeadAuditee = e.getLeadAuditeeId();
        if (fields.containsKey("leadAuditeeId"))
            e.setLeadAuditeeId(fields.get("leadAuditeeId") != null
                    && !fields.get("leadAuditeeId").toString().isBlank()
                    ? Long.parseLong(fields.get("leadAuditeeId").toString()) : null);
        if (fields.containsKey("plannedStart"))
            e.setPlannedStart(fields.get("plannedStart") != null
                    ? java.time.LocalDate.parse(fields.get("plannedStart").toString()).atStartOfDay() : null);
        if (fields.containsKey("plannedEnd"))
            e.setPlannedEnd(fields.get("plannedEnd") != null
                    ? java.time.LocalDate.parse(fields.get("plannedEnd").toString()).atStartOfDay() : null);
        // Audit period: applied together and validated against each other, so a
        // half-edit (kind PERIOD with no end) is refused instead of saved.
        if (fields.containsKey("auditKind") || fields.containsKey("periodStart") || fields.containsKey("periodEnd")) {
            if (e.getStatus() == AuditEngagement.Status.FINAL_REPORT || e.getStatus() == AuditEngagement.Status.CLOSED)
                throw new BusinessException("AUDIT_PERIOD_LOCKED",
                        "The audit period cannot change once the final report stage has started.");
            if (fields.containsKey("auditKind"))
                e.setAuditKind(blank(fields.get("auditKind")) ? null
                        : AuditEngagement.AuditKind.valueOf(fields.get("auditKind").toString().trim().toUpperCase()));
            if (fields.containsKey("periodStart"))
                e.setPeriodStart(blank(fields.get("periodStart")) ? null : java.time.LocalDate.parse(fields.get("periodStart").toString().substring(0, 10)));
            if (fields.containsKey("periodEnd"))
                e.setPeriodEnd(blank(fields.get("periodEnd")) ? null : java.time.LocalDate.parse(fields.get("periodEnd").toString().substring(0, 10)));
            AuditEngagementService.validatePeriod(e.getAuditKind(), e.getPeriodStart(), e.getPeriodEnd());
        }
        // Round 4: require reviewer sign-off before the draft report.
        if (fields.containsKey("reviewSignoffRequired")) {
            Object v = fields.get("reviewSignoffRequired");
            e.setReviewSignoffRequired(v != null && Boolean.parseBoolean(String.valueOf(v)) ? Boolean.TRUE : null);
        }

        engagementRepository.save(e);
        log.info("[AUDIT-ENG] Patched | id={} | fields={}", id, fields.keySet());

        // Same message create() sends, so a lead auditee named later is told too.
        if (e.getLeadAuditeeId() != null && !e.getLeadAuditeeId().equals(previousLeadAuditee)) {
            service.notifyLeadAuditeeAssigned(e);
        }

        // When leadAuditorId is set (Step 2 — Assign Lead Auditors), fire the
        // ENGAGEMENTS_LEAD_ASSIGNED section item completion so the per-engagement
        // item gate closes. Once all engagements in the project have a lead auditor
        // assigned, done==total and the step auto-approves.
        if (fields.containsKey("leadAuditorId")) {
            if (e.getLeadAuditorId() != null) {
                Long performedBy = utilityService.getLoggedInDataContext().getId();
                service.fireProjectSectionEvent(
                        e.getProjectInstanceId(),
                        "ENGAGEMENTS_LEAD_ASSIGNED",
                        id,
                        performedBy
                );
            } else {
                // Cleared — re-open the item so gate doesn't auto-approve with null lead auditor
                service.uncompleteEngagementItem(e.getProjectInstanceId(), "ENGAGEMENTS_LEAD_ASSIGNED", id);
            }
        }

        return ResponseEntity.ok(ApiResponse.success());
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    @GetMapping("/engagements/{id}")
    @Operation(summary = "Get engagement detail — flat response for UniversalModulePage compatibility")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getEngagement(@PathVariable Long id) {
        // A filtered list without a guarded record is not a boundary — the detail
        // page is reachable by URL, so the data would sit one guessed id away.
        AuditEngagement e = engagementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));
        requireOwnedEngagement(e);   // tenant + guest engagement scope, in one place

        // Flat map — same pattern as buildTemplateMap() in AuditLibraryController.
        // UniversalModulePage reads entity.id, entity.name, entity.status etc. directly,
        // so all fields must be at the top level (not nested under an "engagement" key).
        // Sections and controls are intentionally omitted — they have their own endpoints
        // (/engagements/{id}/sections and /engagements/{id}/controls) called by the tab
        // components (EngagementSectionsTab, EngagementControlsTab) directly.
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id",                 e.getId());
        result.put("engagementRef",      e.getEngagementRef());
        result.put("name",               e.getName());
        result.put("description",        e.getDescription());
        result.put("status",             e.getStatus());
        result.put("auditType",          e.getAuditType());
        result.put("frameworkRef",       e.getFrameworkRef());
        result.put("templateId",         e.getTemplateId());
        result.put("projectId",          e.getProjectId());
        result.put("leadAuditorId",      e.getLeadAuditorId());
        result.put("leadAuditeeId",      e.getLeadAuditeeId());
        result.put("ownerId",            e.getOwnerId());
        result.put("plannedStart",       e.getPlannedStart());
        result.put("plannedEnd",         e.getPlannedEnd());
        // Audit period — what the evidence has to cover (EngagementPeriodCard).
        result.put("auditKind",          e.getAuditKind() == null ? null : e.getAuditKind().name());
        result.put("periodStart",        e.getPeriodStart());
        result.put("periodEnd",          e.getPeriodEnd());
        result.put("reviewSignoffRequired", Boolean.TRUE.equals(e.getReviewSignoffRequired()));
        result.put("actualStart",        e.getActualStart());
        result.put("completedAt",        e.getCompletedAt());
        result.put("totalControls",      e.getTotalControls());
        result.put("testedControls",     e.getTestedControls());
        result.put("openFindingCount",   e.getOpenFindingCount());
        result.put("workflowInstanceId", e.getWorkflowInstanceId());
        result.put("projectInstanceId",  e.getProjectInstanceId());
        result.put("tenantId",           e.getTenantId());
        result.put("createdAt",          e.getCreatedAt());
        // ── Step 9: Draft Report Review fields ────────────────────────────────
        result.put("auditOpinion",       e.getAuditOpinion());
        result.put("overallRating",      e.getOverallRating());
        result.put("executiveSummary",   e.getExecutiveSummary());
        result.put("reviewComments",     e.getReviewComments());
        result.put("scopeLimitations",   e.getScopeLimitations());
        result.put("reportVersion",      e.getReportVersion());
        result.put("reviewedAt",         e.getReviewedAt());
        result.put("reviewedBy",         e.getReviewedBy());

        // Attach frozen project snapshot for context — same as before
        if (e.getProjectInstanceId() != null) {
            projectInstanceRepository.findById(e.getProjectInstanceId()).ifPresent(inst -> {
                Map<String, Object> snapshot = new LinkedHashMap<>();
                snapshot.put("id",                  inst.getId());
                snapshot.put("projectNameSnapshot",  inst.getProjectNameSnapshot());
                snapshot.put("projectRefSnapshot",   inst.getProjectRefSnapshot());
                snapshot.put("snapshottedAt",        inst.getSnapshottedAt());
                result.put("projectSnapshot", snapshot);
                // Flat alias for generic breadcrumb parentNameField resolution
                result.put("projectName", inst.getProjectNameSnapshot());
            });
        }

        return ResponseEntity.ok(ApiResponse.success(result));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // HISTORY — proxies to workflow instance history for this engagement
    // Frontend HistoryTab calls GET {apiBasePath}/{id}/history
    // Mirrors IssueController.getHistory().
    // ─────────────────────────────────────────────────────────────────────────

    @GetMapping("/engagements/{id}/history")
    @Operation(summary = "Full chronological history for an engagement's workflow")
    public ResponseEntity<ApiResponse<List<WorkflowHistoryResponse>>> getEngagementHistory(
            @PathVariable Long id) {
        var ctx = utilityService.getLoggedInDataContext();
        List<com.kashi.grc.workflow.domain.WorkflowInstance> instances =
                instanceRepository.findByTenantIdAndEntityTypeAndEntityId(
                        ctx.getTenantId(), "AUDIT_ENGAGEMENT", id);
        if (instances.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(List.of()));
        }
        // BATCHED — same fix as getProjectHistory/getProjectInstanceHistory above.
        List<Long> instanceIds = instances.stream()
                .map(com.kashi.grc.workflow.domain.WorkflowInstance::getId)
                .toList();
        List<WorkflowHistoryResponse> allHistory =
                workflowEngineService.getFullHistoryForInstances(instanceIds);
        return ResponseEntity.ok(ApiResponse.success(allHistory));
    }

    @GetMapping("/engagements/{id}/stats")
    @Operation(summary = "Engagement progress and finding stats")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getStats(@PathVariable Long id) {
        var ctx = utilityService.getLoggedInDataContext();
        return ResponseEntity.ok(ApiResponse.success(
                service.getEngagementStats(id, ctx.getTenantId())));
    }

    @PatchMapping("/engagements/{id}/status")
    @Operation(summary = "Update engagement status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> updateStatus(
            @PathVariable Long id, @RequestBody Map<String, String> body) {
        AuditEngagement e = engagementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));
        requireOwnedEngagement(e);
        e.setStatus(AuditEngagement.Status.valueOf(body.get("status").toUpperCase()));
        engagementRepository.save(e);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("status", e.getStatus());
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // SECTIONS (instance layer)
    // ══════════════════════════════════════════════════════════════════════════

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    @GetMapping("/engagements/{id}/sections")
    @Operation(summary = "List section instances for an engagement, ordered by tree path")
    public ResponseEntity<ApiResponse<List<AuditSectionInstance>>> listSections(
            @PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.success(
                sectionInstanceRepository.findByEngagementIdOrderByPathAscOrderNoAsc(id)));
    }

    /**
     * GET /v1/audit/engagements/{id}/assignable-auditees
     * People who may be made evidence owners on this engagement: the client's
     * own staff who hold audit:control:submit-evidence. No USER_VIEW needed —
     * section owners sub-assigning controls use it.
     *
     * WAS: every user with an AUDITEE-side role, whatever that role allowed —
     * chosen by role side, so someone the submit endpoint would refuse could be
     * offered, and someone who could do the job was hidden if their role sat on
     * another side. See AuditAssignableUsersService.
     */
    @GetMapping("/engagements/{id}/assignable-auditees")
    @Operation(summary = "List users assignable as control auditees for this engagement")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getAssignableAuditees(
            @PathVariable Long id) {
        AuditEngagement e = engagementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));
        requireOwnedEngagement(e);
        return ResponseEntity.ok(ApiResponse.success(assignableUsersService.assignableAuditees(e)));
    }

    /**
     * GET /v1/audit/engagements/{id}/assignable-auditors
     * People who may be made auditors of controls or sections on this
     * engagement: holders of audit:control:record-test-result — the client's
     * own staff on an internal audit, the lead auditor's firm on an external
     * one. Same shape as assignable-auditees.
     */
    @GetMapping("/engagements/{id}/assignable-auditors")
    @Operation(summary = "List users assignable as control/section auditors for this engagement")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getAssignableAuditors(
            @PathVariable Long id) {
        AuditEngagement e = engagementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));
        requireOwnedEngagement(e);
        return ResponseEntity.ok(ApiResponse.success(assignableUsersService.assignableAuditors(e)));
    }

    @PutMapping("/engagements/{id}/sections/{sid}/assign")
    @Operation(summary = "Assign section to an auditor (cascades to children by default)")
    public ResponseEntity<ApiResponse<Void>> assignSection(
            @PathVariable Long id, @PathVariable Long sid,
            @RequestBody Map<String, Object> body) {
        var ctx      = utilityService.getLoggedInDataContext();
        Long auditorId = body.get("auditorId") != null
                ? Long.parseLong(body.get("auditorId").toString()) : null;
        boolean cascade = body.get("cascadeToChildren") == null
                || Boolean.parseBoolean(body.get("cascadeToChildren").toString());
        service.assignSection(id, sid, auditorId, cascade, ctx.getTenantId(), ctx.getId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    @PutMapping("/engagements/{id}/sections/{sid}/assign-auditee")
    @Operation(summary = "Assign a section (and its subtree) to an auditee user for evidence collection")
    public ResponseEntity<ApiResponse<Void>> assignSectionToAuditee(
            @PathVariable Long id, @PathVariable Long sid,
            @RequestBody Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        Long auditeeUserId = body.get("auditeeUserId") != null
                ? Long.parseLong(body.get("auditeeUserId").toString()) : null;
        boolean cascade = body.get("cascadeToChildren") == null
                || Boolean.parseBoolean(body.get("cascadeToChildren").toString());
        service.assignAuditeeToSection(id, sid, auditeeUserId, cascade, ctx.getTenantId(), ctx.getId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    @PostMapping("/engagements/{id}/sections/bulk-assign")
    @Operation(summary = "Bulk-assign auditor and/or auditee to multiple sections in one call",
            description = "Provide sectionIds plus auditorUserId and/or auditeeUserId. Each " +
                    "section reuses the per-section assign logic, so cascadeToChildren behaves " +
                    "the same as single-section assignment (defaults to true).")
    public ResponseEntity<ApiResponse<Map<String, Object>>> bulkAssignSections(
            @PathVariable Long id,
            @RequestBody BulkSectionAssignRequest req) {
        var ctx = utilityService.getLoggedInDataContext();
        int updated = service.bulkAssignSections(id, req, ctx.getId(), ctx.getTenantId());
        return ResponseEntity.ok(ApiResponse.success(Map.of("updated", updated)));
    }

    @PostMapping("/engagements/{id}/sections/{sid}/submit")
    @Operation(summary = "Auditor submits a section — locks test results")
    public ResponseEntity<ApiResponse<Void>> submitSection(
            @PathVariable Long id, @PathVariable Long sid,
            @RequestBody(required = false) Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        boolean cascade = body != null && body.get("cascadeToChildren") != null
                && Boolean.parseBoolean(body.get("cascadeToChildren").toString());
        service.submitSection(id, sid, cascade, ctx.getId(), ctx.getTenantId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    @PostMapping("/engagements/{id}/sections/{sid}/reopen")
    @Operation(summary = "Reopen a submitted section (CAE / lead auditor only)")
    public ResponseEntity<ApiResponse<Void>> reopenSection(
            @PathVariable Long id, @PathVariable Long sid) {
        var ctx = utilityService.getLoggedInDataContext();

        // reopenSection loads the section instance by id alone and clears its
        // submission — the engagement id in the path was decorative.
        requireOwnedEngagement(engagementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id)));

        service.reopenSection(id, sid, ctx.getId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    // ══════════════════════════════════════════════════════════════════════════
    // CONTROLS (instance layer)
    // ══════════════════════════════════════════════════════════════════════════

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    @GetMapping("/engagements/{id}/controls")
    @Operation(summary = "List control instances for an engagement (+ hasPolicy / hasEvidence flags)")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> listControls(
            @PathVariable Long id) {
        // The id was used as-is: any tenant's controls were one guessed id away.
        requireOwnedEngagement(engagementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id)));
        List<AuditControlInstance> controls = controlInstanceRepository.findByEngagementId(id);

        // Per-row "may I act" flags from the SAME guard the write endpoints call,
        // with the engagement-wide lookups done once for the whole list. The
        // controls tab reads these instead of re-deriving a rule of its own —
        // its old rule ("unassigned is open to any role holder") was the hole.
        var ev = controlAccessGuard
                .evaluator(id, utilityService.getLoggedInDataContext().getId())
                .prefetchControls(controls);

        // Two batch queries for the WHOLE list (not per-control):
        //   hasPolicy   — control has >=1 policy instance mapped
        //   hasEvidence — control has >=1 evidence link of ANY status
        //                 (PENDING_REVIEW or ACCEPTED — includes reused evidence)
        Set<Long> withPolicy = policyInstanceControlMappingRepository
                .controlIdsWithPolicyForEngagement(id);
        List<Long> controlIds = controls.stream().map(AuditControlInstance::getId).toList();
        // LIVE links only — a control whose only evidence was rejected (or has
        // expired) no longer shows as having evidence.
        Set<Long> withEvidence = evidenceLinkRepository
                .entityIdsWithLiveLink("AUDIT_CONTROL_INSTANCE", controlIds);
        // Counts for the card badges ("3 tests", "2 policies") — one grouped
        // query each for the whole engagement, like the flags above.
        Map<Long, Long> testCounts = controlInstanceTestMappingRepository
                .countTestsByControlForEngagement(id);
        Map<Long, Long> policyCounts = policyInstanceControlMappingRepository
                .countPoliciesByControlForEngagement(id);

        // Evidence breakdown per control, for the card badges: linked evidence by
        // review status (pending / accepted / verified by an integration) and
        // documents REUSED from elsewhere (document_links.link_type = REFERENCE).
        // An accepted or integration-verified link is evidence the auditor (or the
        // integration) has already approved, so the card treats it as submitted.
        Long listTenantId = utilityService.getLoggedInDataContext().getTenantId();
        Map<Long, Map<String, Long>> linkStatusCounts = new HashMap<>();
        if (!controlIds.isEmpty()) {
            for (Object[] r : evidenceLinkRepository.countByTargetAndStatusGrouped(
                    "AUDIT_CONTROL_INSTANCE", controlIds, listTenantId)) {
                linkStatusCounts.computeIfAbsent((Long) r[0], k -> new HashMap<>())
                        .put(String.valueOf(r[1]), ((Number) r[2]).longValue());
            }
        }
        // Where the live evidence came from — integration checks vs KashiLink
        // reuse — so the card can keep showing the source after submission.
        Map<Long, long[]> sourceCounts = new HashMap<>();
        if (!controlIds.isEmpty()) {
            for (Object[] r : evidenceLinkRepository.countBySourceGrouped(
                    "AUDIT_CONTROL_INSTANCE", controlIds, listTenantId,
                    com.kashi.grc.evidence.domain.EvidenceRecord.CollectionType.MANUAL,
                    com.kashi.grc.evidence.domain.EvidenceLink.Status.AUTOMATION_VERIFIED,
                    com.kashi.grc.evidence.domain.EvidenceLink.Status.PENDING_REVIEW,
                    List.of(com.kashi.grc.evidence.domain.EvidenceLink.Status.PENDING_REVIEW,
                            com.kashi.grc.evidence.domain.EvidenceLink.Status.ACCEPTED,
                            com.kashi.grc.evidence.domain.EvidenceLink.Status.AUTOMATION_VERIFIED))) {
                sourceCounts.put((Long) r[0], new long[]{
                        r[1] == null ? 0 : ((Number) r[1]).longValue(),
                        r[2] == null ? 0 : ((Number) r[2]).longValue(),
                        r[3] == null ? 0 : ((Number) r[3]).longValue()});
            }
        }
        Map<Long, Long> reusedDocCounts = new HashMap<>();
        if (!controlIds.isEmpty()) {
            documentLinkRepository.findByEntityTypeAndEntityIdIn("AUDIT_CONTROL_INSTANCE", controlIds).stream()
                    .filter(l -> "REFERENCE".equalsIgnoreCase(l.getLinkType()))
                    .forEach(l -> reusedDocCounts.merge(l.getEntityId(), 1L, Long::sum));
        }

        // Delegations / send-backs on these controls, for the card badges and the
        // "delegated" filter: who holds it, who handed it out, which side, and
        // whether it is still live. Finished ones are included (live=false) so a
        // delegator can find the controls delegated to someone after the work was
        // submitted — that is when they review it and may ask for a resubmit.
        // Reassigned-away (DISMISSED) ones are not. Newest first.
        // One query for the list, one for the names.
        Map<Long, List<Map<String, Object>>> delegationsByControl = new HashMap<>();
        {
            var live = actionItemRepository.findNonDismissedForEntities("AUDIT_CONTROL_INSTANCE", controlIds,
                    utilityService.getLoggedInDataContext().getTenantId());
            Set<Long> people = new HashSet<>();
            live.forEach(ai -> { if (ai.getAssignedTo() != null) people.add(ai.getAssignedTo());
                                 if (ai.getResolutionReservedFor() != null) people.add(ai.getResolutionReservedFor()); });
            Map<Long, String> names = new HashMap<>();
            if (!people.isEmpty()) delegationUserRepository.findAllById(people).forEach(u -> names.put(u.getId(),
                    u.getFullName() != null && !u.getFullName().isBlank() ? u.getFullName().trim() : u.getEmail()));
            for (var ai : live) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("id",              ai.getId());
                d.put("type",            ai.getRemediationType());
                d.put("side",            com.kashi.grc.audit.service.AuditObligationTypes.CONTROL_AUDITEE_TYPES
                                                 .contains(ai.getRemediationType()) ? "EVIDENCE" : "TESTING");
                d.put("status",          ai.getStatus() != null ? ai.getStatus().name() : null);
                d.put("live",            ai.getStatus() == com.kashi.grc.actionitem.domain.ActionItem.Status.OPEN
                                         || ai.getStatus() == com.kashi.grc.actionitem.domain.ActionItem.Status.IN_PROGRESS
                                         || ai.getStatus() == com.kashi.grc.actionitem.domain.ActionItem.Status.PENDING_REVIEW
                                         || ai.getStatus() == com.kashi.grc.actionitem.domain.ActionItem.Status.PENDING_VALIDATION);
                d.put("resolvedAt",      ai.getResolvedAt());
                d.put("assignedTo",      ai.getAssignedTo());
                d.put("assignedToName",  names.get(ai.getAssignedTo()));
                d.put("delegatedBy",     ai.getResolutionReservedFor());
                d.put("delegatedByName", names.get(ai.getResolutionReservedFor()));
                delegationsByControl.computeIfAbsent(ai.getEntityId(), k -> new ArrayList<>()).add(d);
            }
        }

        List<Map<String, Object>> rows = controls.stream().map(c -> {
            // convertValue preserves EVERY entity field the frontend already reads,
            // so this is additive — no field is lost by switching to a map.
            @SuppressWarnings("unchecked")
            Map<String, Object> m = controlFlagsMapper.convertValue(c, Map.class);
            m.put("hasPolicy",   withPolicy.contains(c.getId()));
            m.put("testCount",   testCounts.getOrDefault(c.getId(), 0L));
            m.put("policyCount", policyCounts.getOrDefault(c.getId(), 0L));
            // hasEvidence combines the legacy submit flag with any evidence link,
            // so reused/linked evidence (pending or accepted) also counts.
            m.put("hasEvidence", c.isAuditeeEvidenceSubmitted() || withEvidence.contains(c.getId()));
            boolean canSubmit = ev.canAct(c, true);
            boolean canRecord = ev.canAct(c, false);
            m.put("canSubmitEvidence", canSubmit);
            m.put("canRecordResult",   canRecord);
            m.put("hasMyObligation",   ev.hasControlObligation(c.getId(), true)
                    || ev.hasControlObligation(c.getId(), false));
            m.put("delegations",       delegationsByControl.getOrDefault(c.getId(), List.of()));
            Map<String, Long> lc = linkStatusCounts.getOrDefault(c.getId(), Map.of());
            long accepted = lc.getOrDefault("ACCEPTED", 0L);
            long verified = lc.getOrDefault("AUTOMATION_VERIFIED", 0L);
            m.put("evidencePendingCount",  lc.getOrDefault("PENDING_REVIEW", 0L));
            m.put("evidenceAcceptedCount", accepted);
            m.put("evidenceVerifiedCount", verified);
            long[] src = sourceCounts.getOrDefault(c.getId(), new long[]{0, 0, 0});
            m.put("integrationEvidenceCount", src[0]);
            // Integration checks that failed and still wait for the auditor —
            // NOT every pending link (a reused link pending from before is not a
            // failed check). A later run of the same check supersedes it.
            m.put("failedCheckCount",      src[2]);
            // Reused = KashiLink pulls from another control + documents reused by reference.
            m.put("reusedEvidenceCount",   src[1] + reusedDocCounts.getOrDefault(c.getId(), 0L));
            m.put("evidenceAccepted",      accepted + verified > 0);
            return m;
        }).toList();

        return ResponseEntity.ok(ApiResponse.success(rows));
    }

    @GetMapping("/engagements/{id}/controls/{cid}")
    @Operation(summary = "Get a single control instance")
    public ResponseEntity<ApiResponse<AuditControlInstance>> getControl(
            @PathVariable Long id, @PathVariable Long cid) {
        return ResponseEntity.ok(ApiResponse.success(requireControlInEngagement(id, cid)));
    }

    /**
     * The engagement is the caller's (tenant + guest scope) and the control is
     * in it. Every control endpoint below took both ids from the path and used
     * the control id alone, so the engagement in the URL was decorative.
     */
    private AuditControlInstance requireControlInEngagement(Long engagementId, Long controlId) {
        requireOwnedEngagement(engagementRepository.findById(engagementId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", engagementId)));
        AuditControlInstance control = controlInstanceRepository.findById(controlId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditControlInstance", controlId));
        if (!Objects.equals(control.getEngagementId(), engagementId)) {
            throw new BusinessException("CONTROL_MISMATCH", "Control does not belong to this engagement");
        }
        return control;
    }

    @PostMapping("/engagements/{id}/controls/{cid}/send-back-evidence")
    @Operation(summary = "Send control back to auditee for additional evidence (auditor action)")
    public ResponseEntity<ApiResponse<Void>> sendBackControlEvidence(
            @PathVariable Long id, @PathVariable Long cid,
            @RequestBody(required = false) Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        // Same guard as recording a result: sending evidence back is an auditor
        // action on that control. The service only checked engagement membership,
        // so anyone holding the permission could bounce any control in the tenant.
        controlAccessGuard.requireCanRecordResult(requireControlInEngagement(id, cid), ctx.getId());
        String reason = body != null && body.get("reason") != null
                ? body.get("reason").toString() : null;
        service.sendBackControlEvidence(id, cid, reason, ctx.getId(), ctx.getTenantId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    /**
     * Submit, in one go, controls whose evidence is LINKED (pulled, reused,
     * auto-tagged) but not yet submitted. Body: { "controlIds": [..] } —
     * optional; omitted or empty = every eligible control in the engagement.
     * Needs audit:evidence:bulk-submit; per-control scope (lead auditee, section
     * owner, or someone allowed to submit that control) and the effects are in
     * AuditEngagementService.bulkSubmitLinkedEvidence. Controls outside scope
     * are skipped and listed in the response.
     */
    @PostMapping("/engagements/{id}/controls/submit-linked-evidence")
    @Operation(summary = "Bulk-submit controls whose linked evidence is not yet submitted")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submitLinkedEvidence(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        requireOwnedEngagement(engagementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id)));
        List<Long> controlIds = new ArrayList<>();
        Object raw = body != null ? body.get("controlIds") : null;
        if (raw instanceof Collection<?> list) {
            for (Object o : list) {
                if (o != null && !o.toString().isBlank()) controlIds.add(Long.parseLong(o.toString()));
            }
        }
        return ResponseEntity.ok(ApiResponse.success(
                service.bulkSubmitLinkedEvidence(id, controlIds, ctx.getId(), ctx.getTenantId())));
    }

    @PostMapping("/engagements/{id}/controls/{cid}/submit-evidence")
    @Operation(summary = "Auditee marks evidence as submitted for this control")
    public ResponseEntity<ApiResponse<Void>> submitControlEvidence(
            @PathVariable Long id, @PathVariable Long cid) {
        var ctx = utilityService.getLoggedInDataContext();
        requireControlInEngagement(id, cid);
        // The assignment check itself is in the service (ControlAccessGuard), so
        // every caller of submitControlEvidence gets it, not only this endpoint.
        service.submitControlEvidence(id, cid, ctx.getId(), ctx.getTenantId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    /**
     * NOTE — two endpoints record a control-level result:
     *   PUT /v1/audit/engagements/{id}/controls/{cid}/test-result   (this one; EngagementControlsTab)
     *   PUT /v1/audit/control-instances/{id}/test-result            (ControlFieldworkTab)
     * Both run the same guard and the same implementation,
     * AuditEngagementService.recordControlResult — counters, section gate,
     * evidence gate (with override reason) and obligation closing are identical
     * whichever screen records the result.
     */
    @PutMapping("/engagements/{id}/controls/{cid}/test-result")
    @Operation(summary = "Record test result for a control")
    public ResponseEntity<ApiResponse<AuditControlInstance>> recordTestResult(
            @PathVariable Long id, @PathVariable Long cid,
            @RequestBody AuditControlTestRequest req) {
        var ctx = utilityService.getLoggedInDataContext();
        // WAS: no guard at all — engagement membership and evidence presence were
        // the whole check, so any auditor in the engagement could conclude any
        // control. Now the same guard as its sibling on /control-instances.
        controlAccessGuard.requireCanRecordResult(requireControlInEngagement(id, cid), ctx.getId());
        return ResponseEntity.ok(ApiResponse.success(
                service.recordTestResult(id, cid, req, ctx.getId(), ctx.getTenantId())));
    }

    @PutMapping("/engagements/{id}/controls/{cid}/assign-auditee")
    @Operation(summary = "Assign a control to an auditee user for evidence collection")
    public ResponseEntity<ApiResponse<Void>> assignControlToAuditee(
            @PathVariable Long id, @PathVariable Long cid,
            @RequestBody Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        requireControlInEngagement(id, cid);
        assertCanActOnControlSection(id, cid, ctx.getId(), "audit:control:assign-auditee");
        java.time.LocalDate dueDate = body.get("evidenceDueDate") != null
                ? java.time.LocalDate.parse(body.get("evidenceDueDate").toString())
                : null;
        service.assignAuditeeToControl(id, cid, body.get("auditeeUserId"), dueDate, ctx.getTenantId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    @PutMapping("/engagements/{id}/controls/{cid}/assign-auditor")
    @Operation(summary = "Assign a control to an auditor for review — explicit per-control assignment, not cascaded from section")
    public ResponseEntity<ApiResponse<Void>> assignControlToAuditor(
            @PathVariable Long id, @PathVariable Long cid,
            @RequestBody Map<String, Object> body) {
        var ctx = utilityService.getLoggedInDataContext();
        requireControlInEngagement(id, cid);
        assertCanActOnControlSection(id, cid, ctx.getId(), "audit:control:assign-auditor");
        Object raw = body.get("auditorUserId");
        Long auditorId = raw != null ? Long.valueOf(raw.toString()) : null;
        service.assignAuditorToControl(id, cid, auditorId, ctx.getTenantId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    @PostMapping("/engagements/{id}/controls/bulk-assign")
    @Operation(summary = "Bulk-assign auditor and/or auditee to multiple controls in one call",
            description = "Provide either controlIds (explicit list) or sectionInstanceId " +
                    "(all controls under that section). Set auditorUserId and/or " +
                    "auditeeUserId. Eliminates N individual PUT calls for 50-100 control engagements.")
    public ResponseEntity<ApiResponse<Map<String, Object>>> bulkAssignControls(
            @PathVariable Long id,
            @RequestBody BulkControlAssignRequest req) {
        var ctx = utilityService.getLoggedInDataContext();
        requireOwnedEngagement(engagementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id)));

        // ── EVERY CONTROL IS AUTHORISED, NOT THE FIRST ───────────────────────
        // This used to check one representative control and apply the verdict to
        // the whole list, so a list starting with one of your own controls was
        // authorised for every control after it. Now each target is checked, for
        // each side being assigned, and the request is refused WHOLE if any
        // fails — naming the controls — because a partial bulk assign is
        // invisible to the caller: the response says "updated N" and nobody
        // notices which ones were silently left out.
        List<AuditControlInstance> targets;
        if (req.getControlIds() != null && !req.getControlIds().isEmpty()) {
            targets = controlInstanceRepository.findAllById(req.getControlIds());
            Set<Long> found = targets.stream().map(AuditControlInstance::getId)
                    .collect(java.util.stream.Collectors.toSet());
            List<Long> missing = req.getControlIds().stream()
                    .filter(cid -> cid != null && !found.contains(cid)).distinct().toList();
            if (!missing.isEmpty()) {
                throw new BusinessException("CONTROLS_NOT_FOUND",
                        "Some controls do not exist: " + missing, HttpStatus.BAD_REQUEST,
                        Map.<String, Object>of("controlIds", missing));
            }
        } else if (req.getSectionInstanceId() != null) {
            targets = controlInstanceRepository
                    .findBySectionInstanceIdOrderByOrderNoAsc(req.getSectionInstanceId());
        } else {
            targets = List.of();   // the service raises MISSING_TARGET
        }

        LinkedHashSet<Long> denied = new LinkedHashSet<>();
        targets.stream().filter(c -> !Objects.equals(c.getEngagementId(), id))
                .forEach(c -> denied.add(c.getId()));
        // Unassigning is assigning to nobody — the same authority per side.
        if (req.getAuditorUserId() != null || Boolean.TRUE.equals(req.getUnassignAuditor())) {
            denied.addAll(deniedForAssignment(id, targets, ctx.getId(), "audit:control:assign-auditor"));
        }
        if (req.getAuditeeUserId() != null || Boolean.TRUE.equals(req.getUnassignAuditee())) {
            denied.addAll(deniedForAssignment(id, targets, ctx.getId(), "audit:control:assign-auditee"));
        }
        if (!denied.isEmpty()) {
            log.warn("[AUDIT-ENG] Bulk assign refused | engagementId={} by={} denied={}",
                    id, ctx.getId(), denied);
            throw new BusinessException("BULK_ASSIGN_DENIED",
                    "Nothing was assigned. You cannot assign " + denied.size() + " of the selected "
                            + "control(s) — they are outside the sections you are the designated "
                            + "owner for, or outside this engagement. Remove them and try again.",
                    HttpStatus.FORBIDDEN,
                    Map.<String, Object>of("deniedControlIds", new ArrayList<>(denied)));
        }

        int updated = service.bulkAssignControls(id, req, ctx.getId(), ctx.getTenantId());
        return ResponseEntity.ok(ApiResponse.success(Map.of("updated", updated)));
    }

    /**
     * Server-side mirror of the frontend's section-ownership gate.
     *
     * Reads the SAME assignment data the frontend already reads — the control's
     * parent section's assignedAuditorId / auditeeAssignedUserId — rather than
     * deriving any side/role logic. No hardcoded "AUDITOR side does X" rules:
     * the workflow's own assignment records (set via Steps 2/3, or by a lead
     * auditor/org-side user) are the single source of truth for who owns what.
     *
     * Pass rule:
     *   1. Caller holds the permission AND the resolved workflow permission set
     *      marks them as the engagement's lead/org-side actor for this step
     *      (i.e. they were ALSO allowed to assign sections in Steps 2/3 — proxy
     *      for "lead/org", reusing vc.permissions rather than hardcoding side) — OR
     *   2. Caller is recorded as the control's parent section's assigned auditor
     *      (for assign-auditee) — i.e. they own this section already.
     */
    private void assertCanActOnControlSection(Long engagementId, Long controlInstanceId,
                                              Long callerId, String requiredPermission) {
        var control = controlInstanceRepository.findById(controlInstanceId).orElse(null);
        if (control == null) return; // 404 will be raised downstream by the service

        if (!deniedForAssignment(engagementId, List.of(control), callerId, requiredPermission).isEmpty()) {
            throw new BusinessException(
                    "ACCESS_DENIED",
                    "You can only assign within sections you are the designated auditor for.");
        }
    }

    /**
     * The rule assertCanActOnControlSection always applied, for a whole list:
     * the ids of the controls the caller may NOT assign on the given side.
     *
     * The workflow permission set is resolved ONCE rather than per control —
     * resolveForModule runs several queries, and a 100-control bulk assign would
     * otherwise run it 100 times. Section rows are cached across the walk.
     */
    private List<Long> deniedForAssignment(Long engagementId, List<AuditControlInstance> controls,
                                           Long callerId, String requiredPermission) {
        // The rule now lives in ControlAccessGuard so the control-instance assign
        // endpoint applies the SAME one (it used to check the auditor-result rule
        // for an auditee assignment). Behaviour here is unchanged.
        return controlAccessGuard.deniedForAssignment(engagementId, controls, callerId,
                !"audit:control:assign-auditor".equals(requiredPermission));
    }



    // ── ENGAGEMENT STATUS TRANSITIONS ─────────────────────────────────────────
    // These replace the generic PATCH /status for the specific lifecycle steps
    // so Screen Designer action buttons can target named endpoints with clear
    // intent and correct side-effect logic (timestamps, counter updates).

    @PostMapping("/engagements/{id}/activate")
    @Operation(summary = "Activate engagement — PLANNING → FIELDWORK, sets actualStart")
    public ResponseEntity<ApiResponse<Map<String, Object>>> activate(@PathVariable Long id) {
        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditEngagement e = engagementRepository.findById(id)
                .filter(eng -> eng.getTenantId().equals(tenantId))
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));

        if (e.getStatus() != AuditEngagement.Status.PLANNING) {
            throw new BusinessException("INVALID_TRANSITION",
                    "Engagement must be in PLANNING status to activate. Current: " + e.getStatus(),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        e.setStatus(AuditEngagement.Status.FIELDWORK);
        e.setActualStart(LocalDateTime.now());
        engagementRepository.save(e);

        // Advance the workflow: approve ONLY the current user's own PENDING ACTOR task.
        // "Engagement Setup" is a FILL step — clicking Activate IS the GRC Manager's
        // completion action for their own task. Other actors (e.g. co-auditors) must
        // approve their own tasks from their own inbox.
        // For ANY_ONE steps, this one approval satisfies the step and expires other tasks.
        // For ALL steps, the step waits until every actor has approved from their own inbox.
        if (e.getWorkflowInstanceId() != null) {
            stepInstanceRepository.findByWorkflowInstanceIdAndStatus(
                    e.getWorkflowInstanceId(), com.kashi.grc.workflow.enums.StepStatus.IN_PROGRESS
            ).forEach(stepInstance -> {
                taskInstanceRepository
                        .findByStepInstanceIdAndStatus(stepInstance.getId(), TaskStatus.PENDING)
                        .stream()
                        .filter(t -> t.getTaskRole() == TaskRole.ACTOR)
                        .filter(t -> ctx.getId().equals(t.getAssignedUserId())) // ← ONLY current user's task
                        .forEach(t -> {
                            try {
                                TaskActionRequest req = new TaskActionRequest();
                                req.taskInstanceId = t.getId();
                                req.actionType     = ActionType.APPROVE;
                                workflowEngineService.performAction(req, ctx.getId());
                                log.info("[AUDIT-ENG] Activate → approved task #{} (step '{}')",
                                        t.getId(), stepInstance.getSnapName());
                            } catch (Exception ex) {
                                log.warn("[AUDIT-ENG] Could not approve task #{} on activate: {}",
                                        t.getId(), ex.getMessage());
                            }
                        });
            });
        }

        log.info("[AUDIT-ENG] Activated | id={} | by={}", id, ctx.getId());
        return ResponseEntity.ok(ApiResponse.success(
                // responseMap, not Map.of: actualStart is null until the engagement
                // is actually started, and Map.of throws NPE on a null value.
                responseMap("id", id, "status", e.getStatus(), "actualStart", e.getActualStart())));
    }

    @PostMapping("/engagements/{id}/start-evidence-review")
    @Operation(summary = "Move to evidence review — FIELDWORK → EVIDENCE_REVIEW")
    public ResponseEntity<ApiResponse<Map<String, Object>>> startEvidenceReview(@PathVariable Long id) {
        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditEngagement e = engagementRepository.findById(id)
                .filter(eng -> eng.getTenantId().equals(tenantId))
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));

        if (e.getStatus() != AuditEngagement.Status.FIELDWORK) {
            throw new BusinessException("INVALID_TRANSITION",
                    "Engagement must be in FIELDWORK to start evidence review. Current: " + e.getStatus(),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        e.setStatus(AuditEngagement.Status.EVIDENCE_REVIEW);
        engagementRepository.save(e);

        log.info("[AUDIT-ENG] Evidence review started | id={} | by={}", id, ctx.getId());
        return ResponseEntity.ok(ApiResponse.success(Map.of("id", id, "status", e.getStatus())));
    }

    @PostMapping("/engagements/{id}/start-draft-report")
    @Operation(summary = "Move to draft report — EVIDENCE_REVIEW → DRAFT_REPORT")
    public ResponseEntity<ApiResponse<Map<String, Object>>> startDraftReport(@PathVariable Long id) {
        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditEngagement e = engagementRepository.findById(id)
                .filter(eng -> eng.getTenantId().equals(tenantId))
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));

        if (e.getStatus() != AuditEngagement.Status.EVIDENCE_REVIEW) {
            throw new BusinessException("INVALID_TRANSITION",
                    "Engagement must be in EVIDENCE_REVIEW to draft report. Current: " + e.getStatus(),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }
        // Round 4: with reviewer sign-off required, every concluded control and
        // test needs a reviewer before the report is drafted.
        if (Boolean.TRUE.equals(e.getReviewSignoffRequired())) {
            Map<String, Object> pending = testRunService.pendingReview(id);
            long c = ((Number) pending.get("controls")).longValue(), t = ((Number) pending.get("tests")).longValue();
            if (c + t > 0)
                throw new BusinessException("REVIEW_SIGNOFF_PENDING",
                        c + " control(s) and " + t + " test(s) are concluded but not yet signed off by a reviewer.",
                        HttpStatus.UNPROCESSABLE_ENTITY);
        }

        e.setStatus(AuditEngagement.Status.DRAFT_REPORT);
        e.setSubmittedAt(LocalDateTime.now());
        e.setSubmittedBy(ctx.getId());
        engagementRepository.save(e);

        log.info("[AUDIT-ENG] Draft report started | id={} | by={}", id, ctx.getId());
        return ResponseEntity.ok(ApiResponse.success(Map.of("id", id, "status", e.getStatus())));
    }

    @PostMapping("/engagements/{id}/complete")
    @Operation(summary = "Complete engagement — DRAFT_REPORT/FINAL_REPORT → CLOSED, sets completedAt")
    public ResponseEntity<ApiResponse<Map<String, Object>>> complete(@PathVariable Long id) {
        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditEngagement e = engagementRepository.findById(id)
                .filter(eng -> eng.getTenantId().equals(tenantId))
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));

        if (e.getStatus() == AuditEngagement.Status.CLOSED
                || e.getStatus() == AuditEngagement.Status.CANCELLED) {
            throw new BusinessException("INVALID_TRANSITION",
                    "Engagement is already " + e.getStatus(),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        e.setStatus(AuditEngagement.Status.CLOSED);
        e.setCompletedAt(LocalDateTime.now());
        engagementRepository.save(e);

        log.info("[AUDIT-ENG] Completed | id={} | by={}", id, ctx.getId());
        return ResponseEntity.ok(ApiResponse.success(
                // completedAt is nullable for the same reason — see responseMap.
                responseMap("id", id, "status", e.getStatus(), "completedAt", e.getCompletedAt())));
    }

    @PostMapping("/engagements/{id}/cancel")
    @Operation(summary = "Cancel engagement — any status → CANCELLED")
    public ResponseEntity<ApiResponse<Map<String, Object>>> cancel(@PathVariable Long id) {
        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditEngagement e = engagementRepository.findById(id)
                .filter(eng -> eng.getTenantId().equals(tenantId))
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));

        e.setStatus(AuditEngagement.Status.CANCELLED);
        engagementRepository.save(e);

        log.info("[AUDIT-ENG] Cancelled | id={} | by={}", id, ctx.getId());
        return ResponseEntity.ok(ApiResponse.success(Map.of("id", id, "status", e.getStatus())));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // STEP 9 — Draft Report Review
    // PUT /v1/audit/engagements/{id}/report-review
    // Side: AUDITOR (section auditors Rohit/Kavya), approval_type=ALL
    // Saves audit opinion + narrative. Completing the task advances to Step 10.
    // ══════════════════════════════════════════════════════════════════════════

    @PutMapping("/engagements/{id}/report-review")
    @Operation(summary = "Step 9 — Submit draft report review (audit opinion + narrative)")
    public ResponseEntity<ApiResponse<Void>> submitReportReview(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body) {

        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditEngagement e = engagementRepository.findById(id)
                .filter(eng -> eng.getTenantId().equals(tenantId))
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", id));

        if (body.containsKey("auditOpinion"))    e.setAuditOpinion((String) body.get("auditOpinion"));
        if (body.containsKey("overallRating"))   e.setOverallRating((String) body.get("overallRating"));
        if (body.containsKey("executiveSummary"))e.setExecutiveSummary((String) body.get("executiveSummary"));
        if (body.containsKey("reviewComments"))  e.setReviewComments((String) body.get("reviewComments"));
        if (body.containsKey("scopeLimitations"))e.setScopeLimitations((String) body.get("scopeLimitations"));
        if (body.containsKey("reportVersion") && body.get("reportVersion") != null) {
            String rv = body.get("reportVersion").toString().trim();
            if (!rv.isEmpty()) e.setReportVersion(Integer.parseInt(rv));
        }
        e.setReviewedBy(ctx.getId());
        e.setReviewedAt(LocalDateTime.now());
        engagementRepository.save(e);

        log.info("[AUDIT-ENG] Report review submitted | engagementId={} | opinion={} | by={}",
                id, e.getAuditOpinion(), ctx.getId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    // ══════════════════════════════════════════════════════════════════════════
    // STEP 11 — Cross-Framework Consolidation
    // PUT /v1/audit/project-instances/{id}/consolidation
    // Side: ORGANIZATION (project owner), ENTITY_OWNER, REVIEW
    // ══════════════════════════════════════════════════════════════════════════

    @PutMapping("/project-instances/{id}/consolidation")
    @Operation(summary = "Step 11 — Submit cross-framework consolidation notes")
    public ResponseEntity<ApiResponse<Void>> submitConsolidation(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body) {

        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditProjectInstance p = projectInstanceRepository.findByTenantIdAndId(tenantId, id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProjectInstance", id));

        if (body.containsKey("crossFrameworkNotes")) p.setCrossFrameworkNotes((String) body.get("crossFrameworkNotes"));
        if (body.containsKey("programmeRisk"))       p.setProgrammeRisk((String) body.get("programmeRisk"));
        projectInstanceRepository.save(p);

        log.info("[AUDIT-PROJ-INST] Consolidation submitted | instanceId={} | by={}", id, ctx.getId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    // ══════════════════════════════════════════════════════════════════════════
    // STEP 12 — Management Response
    // PUT /v1/audit/project-instances/{id}/management-response
    // Side: ORGANIZATION, ENTITY_OWNER, FILL
    // ══════════════════════════════════════════════════════════════════════════

    @PutMapping("/project-instances/{id}/management-response")
    @Operation(summary = "Step 12 — Submit formal management response to the audit report")
    public ResponseEntity<ApiResponse<Void>> submitManagementResponse(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body) {

        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditProjectInstance p = projectInstanceRepository.findByTenantIdAndId(tenantId, id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProjectInstance", id));

        if (body.containsKey("managementResponse"))   p.setManagementResponse((String) body.get("managementResponse"));
        if (body.containsKey("acceptanceOfFindings")) p.setAcceptanceOfFindings((String) body.get("acceptanceOfFindings"));
        if (body.containsKey("correctiveActions"))    p.setCorrectiveActions((String) body.get("correctiveActions"));
        if (body.containsKey("committedClosureDate") && body.get("committedClosureDate") != null) {
            String d = body.get("committedClosureDate").toString().trim();
            if (!d.isEmpty()) p.setCommittedClosureDate(java.time.LocalDate.parse(d));
        }
        projectInstanceRepository.save(p);

        log.info("[AUDIT-PROJ-INST] Management response submitted | instanceId={} | by={}", id, ctx.getId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    // ══════════════════════════════════════════════════════════════════════════
    // STEP 13 — Executive Sign-off
    // PUT /v1/audit/project-instances/{id}/sign-off
    // Side: ORGANIZATION (CISO), ROLE_BASED, APPROVE
    // ══════════════════════════════════════════════════════════════════════════

    @PutMapping("/project-instances/{id}/sign-off")
    @Operation(summary = "Step 13 — CISO executive sign-off and programme closure")
    public ResponseEntity<ApiResponse<Void>> submitExecutiveSignOff(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body) {

        var ctx       = utilityService.getLoggedInDataContext();
        Long tenantId = ctx.getTenantId();

        AuditProjectInstance p = projectInstanceRepository.findByTenantIdAndId(tenantId, id)
                .orElseThrow(() -> new ResourceNotFoundException("AuditProjectInstance", id));

        if (body.containsKey("executiveSignOff"))  p.setExecutiveSignOff((String) body.get("executiveSignOff"));
        if (body.containsKey("programmeOutcome"))  p.setProgrammeOutcome((String) body.get("programmeOutcome"));
        if (body.containsKey("closureStatement"))  p.setClosureStatement((String) body.get("closureStatement"));
        if (body.containsKey("nextAuditDue") && body.get("nextAuditDue") != null) {
            String d = body.get("nextAuditDue").toString().trim();
            if (!d.isEmpty()) p.setNextAuditDue(java.time.LocalDate.parse(d));
        }
        p.setSignedOffBy(ctx.getId());
        p.setSignedOffAt(LocalDateTime.now());
        projectInstanceRepository.save(p);

        log.info("[AUDIT-PROJ-INST] Executive sign-off | instanceId={} | outcome={} | by={}",
                id, p.getProgrammeOutcome(), ctx.getId());
        return ResponseEntity.ok(ApiResponse.success());
    }

    private static boolean blank(Object v) {
        return v == null || v.toString().isBlank();
    }
}
