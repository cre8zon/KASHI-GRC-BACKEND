package com.kashi.grc.evidence.controller;

import com.kashi.grc.audit.domain.AuditControlInstance;
import com.kashi.grc.audit.repository.AuditControlInstanceRepository;
import com.kashi.grc.audit.service.ControlAccessGuard;
import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.repository.DbRepository;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.evidence.domain.EvidenceRequest;
import com.kashi.grc.evidence.repository.EvidenceRequestRepository;
import com.kashi.grc.evidence.service.EvidenceRequestAccessPolicy;
import com.kashi.grc.evidence.service.EvidenceRequestService;
import com.kashi.grc.usermanagement.domain.User;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Evidence library ("Documents") — module blueprint EVIDENCE_REQUEST.
 *
 *   GET    /v1/evidence-requests                    ?origin=ORG (default) | GLOBAL (KashiGuard templates)
 *   GET    /v1/evidence-requests/stats
 *   GET    /v1/evidence-requests/{id}
 *   POST   /v1/evidence-requests                    create (evidence_request:manage)
 *   PUT    /v1/evidence-requests/{id}               edit
 *   DELETE /v1/evidence-requests/{id}               remove from the library (versions are kept)
 *   POST   /v1/evidence-requests/{id}/not-applicable { remarks }
 *   POST   /v1/evidence-requests/{id}/reactivate
 *   POST   /v1/evidence-requests/library/{id}/adopt  copy a KashiGuard template
 *   POST   /v1/evidence-requests/library/adopt-all
 *   GET    /v1/evidence-requests/{id}/versions
 *   PATCH  /v1/evidence-requests/{id}/versions/{recordId}   { effectiveDate }
 *   GET    /v1/evidence-requests/{id}/linked-audits         controls and tests a version reached
 *   GET    /v1/evidence-requests/{id}/linked-citations      framework clauses through the UCF
 *   GET    /v1/evidence-requests/for-control-instance/{id}  library documents a control asks for
 *   POST   /v1/evidence-requests/engagements/{id}/accept    accept all pending library evidence in one engagement
 *
 * Versions are uploaded through the shared evidence uploader against
 * entityType EVIDENCE_REQUEST; EvidenceRequestAccessPolicy decides who may.
 */
@RestController
@RequestMapping("/v1/evidence-requests")
@RequiredArgsConstructor
@Tag(name = "Evidence library", description = "Standing evidence requests and their versions")
public class EvidenceRequestController {

    private final EvidenceRequestService         service;
    private final EvidenceRequestRepository      repository;
    private final AuditControlInstanceRepository controlInstanceRepository;
    private final ControlAccessGuard             controlAccessGuard;
    private final UtilityService                 utilityService;
    private final DbRepository                   dbRepository;
    private final PermissionGate                 permissionGate;
    private final com.kashi.grc.evidence.service.EvidenceHybridService hybridService;

    private static final String READ   = EvidenceRequestAccessPolicy.READ;
    private static final String MANAGE = EvidenceRequestAccessPolicy.MANAGE;

    // ── List and read ─────────────────────────────────────────────────────────

    @GetMapping
    @Operation(summary = "The evidence library — your documents, or KashiGuard templates with ?origin=GLOBAL")
    public ResponseEntity<ApiResponse<Object>> list(@RequestParam Map<String, String> allParams) {
        permissionGate.require(READ, MANAGE);
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        boolean templates = "GLOBAL".equalsIgnoreCase(allParams.get("origin"));
        Set<Long> adopted = templates
                ? repository.findByTenantIdAndIsDeletedFalse(tenantId).stream()
                    .map(EvidenceRequest::getSourceTemplateId).filter(Objects::nonNull).collect(Collectors.toSet())
                : Set.of();
        Map<Long, String> ownerNames = new HashMap<>();

        return ResponseEntity.ok(ApiResponse.success(dbRepository.findAll(
                EvidenceRequest.class,
                utilityService.getpageDetails(allParams),
                (cb, root) -> {
                    List<jakarta.persistence.criteria.Predicate> p = new ArrayList<>();
                    p.add(templates ? cb.isNull(root.get("tenantId")) : cb.equal(root.get("tenantId"), tenantId));
                    p.add(cb.isFalse(root.get("isDeleted")));
                    String status = allParams.get("status");
                    if (status != null && !status.isBlank())
                        p.add(cb.equal(root.get("status"), EvidenceRequest.Status.valueOf(status)));
                    String cadence = allParams.get("cadence");
                    if (cadence != null && !cadence.isBlank())
                        p.add(cb.equal(root.get("cadence"), EvidenceRequest.Cadence.valueOf(cadence)));
                    String owner = allParams.get("ownerId");
                    if (owner != null && !owner.isBlank())
                        p.add(cb.equal(root.get("ownerId"), Long.parseLong(owner)));
                    if ("true".equalsIgnoreCase(allParams.get("unowned")))
                        p.add(cb.isNull(root.get("ownerId")));
                    return p;
                },
                (cb, root) -> {
                    Map<String, jakarta.persistence.criteria.Path<?>> f = new HashMap<>();
                    f.put("title",          root.get("title"));
                    f.put("request_ref",    root.get("requestRef"));
                    f.put("requestref",     root.get("requestRef"));
                    f.put("control_code",   root.get("controlCode"));
                    f.put("controlcode",    root.get("controlCode"));
                    f.put("cadence",        root.get("cadence"));
                    f.put("status",         root.get("status"));
                    f.put("next_due_at",    root.get("nextDueAt"));
                    f.put("nextdueat",      root.get("nextDueAt"));
                    f.put("last_version_at", root.get("lastVersionAt"));
                    f.put("lastversionat",  root.get("lastVersionAt"));
                    f.put("created_at",     root.get("createdAt"));
                    return f;
                },
                r -> {
                    if (r.getOwnerId() != null && !ownerNames.containsKey(r.getOwnerId()))
                        ownerNames.putAll(service.names(Set.of(r.getOwnerId())));
                    Map<String, Object> m = view(r, ownerNames.get(r.getOwnerId()));
                    m.put("adopted", templates && adopted.contains(r.getId()));
                    return m;
                })));
    }

    @GetMapping("/stats")
    @Operation(summary = "Counts by status, for the list tiles and dashboard")
    public ResponseEntity<ApiResponse<Map<String, Object>>> stats() {
        permissionGate.require(READ, MANAGE);
        return ResponseEntity.ok(ApiResponse.success(service.stats(utilityService.getLoggedInDataContext().getTenantId())));
    }

    @GetMapping("/{id}")
    @Operation(summary = "One document")
    public ResponseEntity<ApiResponse<Map<String, Object>>> get(@PathVariable Long id) {
        permissionGate.require(READ, MANAGE);
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        EvidenceRequest r = service.getReadable(id, tenantId);
        if (r.getTenantId() != null) {
            // Uploads to a request without a code publish no event; opening it catches up.
            service.recomputeAndSave(id);
            r = service.getReadable(id, tenantId);
        }
        Map<String, Object> m = view(r, service.names(r.getOwnerId() == null ? Set.of() : Set.of(r.getOwnerId())).get(r.getOwnerId()));
        m.put("description", r.getDescription());
        m.put("guidance", r.getGuidance());
        m.put("notApplicableReason", r.getNotApplicableReason());
        m.put("reminderDays", r.getReminderDays());
        m.put("integrationCheckKey", r.getIntegrationCheckKey());
        m.put("approvalRequired", Boolean.TRUE.equals(r.getApprovalRequired()));
        m.put("canApprove", r.getTenantId() != null && (permissionGate.isPlatform() || permissionGate.hasAny(MANAGE)));
        m.put("canUpload", r.getTenantId() != null && r.getNotApplicableReason() == null
                && (permissionGate.isPlatform() || permissionGate.hasAny(MANAGE)
                    || Objects.equals(r.getOwnerId(), utilityService.getLoggedInDataContext().getId())));
        return ResponseEntity.ok(ApiResponse.success(m));
    }

    // ── Write ─────────────────────────────────────────────────────────────────

    @PostMapping
    @Operation(summary = "Add a document to the library")
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(@RequestBody Map<String, Object> body) {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        // A platform user's documents are KashiGuard templates every organisation can adopt.
        EvidenceRequest r = service.create(body, ctx.getId(), ctx.getTenantId(), permissionGate.isPlatform());
        return ResponseEntity.ok(ApiResponse.success(view(r, null)));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Edit a document")
    public ResponseEntity<ApiResponse<Map<String, Object>>> update(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        return ResponseEntity.ok(ApiResponse.success(view(service.update(id, body, ctx.getId(), ctx.getTenantId(),
                permissionGate.isPlatform()), null)));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Remove from the library — its versions stay as evidence")
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable Long id) {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        service.delete(id, ctx.getId(), ctx.getTenantId(), permissionGate.isPlatform());
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    @PostMapping("/{id}/not-applicable")
    @Operation(summary = "Mark not applicable — a reason is required")
    public ResponseEntity<ApiResponse<Map<String, Object>>> notApplicable(@PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        Object reason = body == null ? null : (body.get("remarks") != null ? body.get("remarks") : body.get("reason"));
        return ResponseEntity.ok(ApiResponse.success(view(service.markNotApplicable(id,
                reason == null ? null : String.valueOf(reason), ctx.getId(), ctx.getTenantId()), null)));
    }

    @PostMapping("/{id}/reactivate")
    @Operation(summary = "Undo not applicable")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reactivate(@PathVariable Long id) {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        return ResponseEntity.ok(ApiResponse.success(view(service.reactivate(id, ctx.getId(), ctx.getTenantId()), null)));
    }

    @PostMapping("/library/{id}/adopt")
    @Operation(summary = "Adopt a KashiGuard template as your own document")
    public ResponseEntity<ApiResponse<Map<String, Object>>> adopt(@PathVariable Long id) {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        return ResponseEntity.ok(ApiResponse.success(view(service.adopt(id, ctx.getId(), ctx.getTenantId()), null)));
    }

    @PostMapping("/library/adopt-all")
    @Operation(summary = "Adopt every KashiGuard template you do not have yet")
    public ResponseEntity<ApiResponse<Map<String, Object>>> adoptAll() {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        return ResponseEntity.ok(ApiResponse.success(service.adoptAll(ctx.getId(), ctx.getTenantId())));
    }

    // ── Versions and where they are used ─────────────────────────────────────

    @GetMapping("/{id}/versions")
    @Operation(summary = "Every version, newest first, with effective date, fingerprint and audit use")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> versions(@PathVariable Long id) {
        permissionGate.require(READ, MANAGE);
        return ResponseEntity.ok(ApiResponse.success(service.versions(id, utilityService.getLoggedInDataContext().getTenantId())));
    }

    @PatchMapping("/{id}/versions/{recordId}")
    @Operation(summary = "Set the date a version was true (not when it was uploaded)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setEffectiveDate(@PathVariable Long id, @PathVariable Long recordId,
            @RequestBody Map<String, Object> body) {
        User ctx = utilityService.getLoggedInDataContext();
        EvidenceRequest r = service.getOwned(id, ctx.getTenantId());
        if (!Objects.equals(r.getOwnerId(), ctx.getId())) permissionGate.require(MANAGE);
        Object d = body.get("effectiveDate");
        return ResponseEntity.ok(ApiResponse.success(service.setEffectiveDate(id, recordId,
                d == null ? null : String.valueOf(d), ctx.getId(), ctx.getTenantId())));
    }

    @GetMapping("/{id}/linked-audits")
    @Operation(summary = "The audit controls and tests this document's versions reached")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> linkedAudits(@PathVariable Long id) {
        permissionGate.require(READ, MANAGE);
        return ResponseEntity.ok(ApiResponse.success(service.linkedAudits(id, utilityService.getLoggedInDataContext().getTenantId())));
    }

    // ── Save to library, suggestions, hybrid drafts ──────────────────────────

    @PostMapping("/{id}/versions/from-document/{documentId}")
    @Operation(summary = "Save a one-off audit upload as a version of this document")
    public ResponseEntity<ApiResponse<Map<String, Object>>> saveFromDocument(@PathVariable Long id, @PathVariable Long documentId) {
        User ctx = utilityService.getLoggedInDataContext();
        return ResponseEntity.ok(ApiResponse.success(service.saveFromDocument(id, documentId, ctx.getId(), ctx.getTenantId())));
    }

    @PostMapping("/{id}/versions/{recordId}/approve")
    @Operation(summary = "Approve a version — releases it to audits; never by its uploader")
    public ResponseEntity<ApiResponse<Map<String, Object>>> approveVersion(@PathVariable Long id, @PathVariable Long recordId,
            @RequestBody(required = false) Map<String, Object> body) {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        Object note = body == null ? null : body.get("remarks");
        return ResponseEntity.ok(ApiResponse.success(service.decideVersion(id, recordId, true,
                note == null ? null : String.valueOf(note), ctx.getId(), ctx.getTenantId())));
    }

    @PostMapping("/{id}/versions/{recordId}/reject")
    @Operation(summary = "Reject a version — a reason is required")
    public ResponseEntity<ApiResponse<Map<String, Object>>> rejectVersion(@PathVariable Long id, @PathVariable Long recordId,
            @RequestBody(required = false) Map<String, Object> body) {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        Object note = body == null ? null : body.get("remarks");
        return ResponseEntity.ok(ApiResponse.success(service.decideVersion(id, recordId, false,
                note == null ? null : String.valueOf(note), ctx.getId(), ctx.getTenantId())));
    }

    @GetMapping("/suggestions")
    @Operation(summary = "Controls you already upload evidence for that have no library document yet")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> suggestions() {
        permissionGate.require(MANAGE);
        return ResponseEntity.ok(ApiResponse.success(service.suggestions(utilityService.getLoggedInDataContext().getTenantId())));
    }

    @PostMapping("/suggestions/{controlCode}/create")
    @Operation(summary = "Create the suggested document, with the latest matching upload as its first version")
    public ResponseEntity<ApiResponse<Map<String, Object>>> createFromSuggestion(@PathVariable String controlCode) {
        permissionGate.require(MANAGE);
        User ctx = utilityService.getLoggedInDataContext();
        return ResponseEntity.ok(ApiResponse.success(view(service.createFromSuggestion(controlCode, ctx.getId(), ctx.getTenantId()), null)));
    }

    @GetMapping("/{id}/drafts")
    @Operation(summary = "Integration runs waiting to be signed off as versions (hybrid collection)")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> drafts(@PathVariable Long id) {
        permissionGate.require(READ, MANAGE);
        return ResponseEntity.ok(ApiResponse.success(hybridService.drafts(id, utilityService.getLoggedInDataContext().getTenantId())));
    }

    @PostMapping("/{id}/drafts/{draftId}/sign-off")
    @Operation(summary = "Sign off an integration run as a version of this document")
    public ResponseEntity<ApiResponse<Map<String, Object>>> signOffDraft(@PathVariable Long id, @PathVariable Long draftId,
            @RequestBody(required = false) Map<String, Object> body) {
        User ctx = utilityService.getLoggedInDataContext();
        EvidenceRequest r = service.getOwned(id, ctx.getTenantId());
        if (!Objects.equals(r.getOwnerId(), ctx.getId())) permissionGate.require(MANAGE);
        Object note = body == null ? null : body.get("remarks");
        return ResponseEntity.ok(ApiResponse.success(hybridService.signOff(id, draftId,
                note == null ? null : String.valueOf(note), ctx.getId(), ctx.getTenantId())));
    }

    @PostMapping("/{id}/drafts/{draftId}/discard")
    @Operation(summary = "Discard an integration run — a reason is required")
    public ResponseEntity<ApiResponse<Void>> discardDraft(@PathVariable Long id, @PathVariable Long draftId,
            @RequestBody(required = false) Map<String, Object> body) {
        User ctx = utilityService.getLoggedInDataContext();
        EvidenceRequest r = service.getOwned(id, ctx.getTenantId());
        if (!Objects.equals(r.getOwnerId(), ctx.getId())) permissionGate.require(MANAGE);
        Object note = body == null ? null : body.get("remarks");
        hybridService.discard(id, draftId, note == null ? null : String.valueOf(note), ctx.getId(), ctx.getTenantId());
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    @GetMapping("/{id}/history")
    @Operation(summary = "Created, adopted, each version and not-applicable, newest first")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> history(@PathVariable Long id) {
        permissionGate.require(READ, MANAGE);
        return ResponseEntity.ok(ApiResponse.success(service.history(id, utilityService.getLoggedInDataContext().getTenantId())));
    }

    @GetMapping("/{id}/linked-citations")
    @Operation(summary = "The framework clauses this document serves, through its common control")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> linkedCitations(@PathVariable Long id) {
        permissionGate.require(READ, MANAGE);
        return ResponseEntity.ok(ApiResponse.success(service.linkedCitations(id, utilityService.getLoggedInDataContext().getTenantId())));
    }

    @GetMapping("/for-control-instance/{controlInstanceId}")
    @Operation(summary = "Library documents a control in an audit asks for, and the version that counts for it")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> forControl(@PathVariable Long controlInstanceId) {
        AuditControlInstance c = controlInstanceRepository.findById(controlInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditControlInstance", controlInstanceId));
        controlAccessGuard.requireReadable(c.getTenantId(), c.getEngagementId());
        return ResponseEntity.ok(ApiResponse.success(service.forControlInstance(controlInstanceId, c.getTenantId())));
    }

    @PostMapping("/engagements/{engagementId}/accept")
    @Operation(summary = "Accept every library version awaiting review in this engagement — each link is reviewer-checked")
    public ResponseEntity<ApiResponse<Map<String, Object>>> acceptForEngagement(@PathVariable Long engagementId) {
        User ctx = utilityService.getLoggedInDataContext();
        controlAccessGuard.requireReadable(ctx.getTenantId(), engagementId);
        return ResponseEntity.ok(ApiResponse.success(service.acceptLibraryEvidence(engagementId, ctx.getId(), ctx.getTenantId())));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private Map<String, Object> view(EvidenceRequest r, String ownerName) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id",            r.getId());
        m.put("requestRef",    r.getRequestRef());
        m.put("title",         r.getTitle());
        m.put("controlCode",   r.getControlCode());
        m.put("cadence",       r.getCadence().name());
        m.put("timeRule",      r.getTimeRule().name());
        m.put("status",        r.getStatus().name());
        m.put("ownerId",       r.getOwnerId());
        m.put("ownerName",     ownerName);
        m.put("lastVersionAt", r.getLastVersionAt());
        m.put("nextDueAt",     r.getNextDueAt());
        m.put("versionCount",  r.getVersionCount());
        m.put("origin",        r.getTenantId() == null ? "GLOBAL" : "ORG");
        m.put("isTemplate",    r.getTenantId() == null);
        // editable=false marks a template row: the list shows Adopt instead of Edit / Delete.
        m.put("editable",      r.getTenantId() != null || permissionGate.isPlatform());
        m.put("createdAt",     r.getCreatedAt());
        return m;
    }
}
