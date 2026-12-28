package com.kashi.grc.evidence.service;

import com.kashi.grc.audit.domain.AuditControlInstance;
import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.domain.AuditTestInstance;
import com.kashi.grc.audit.repository.AuditControlInstanceRepository;
import com.kashi.grc.audit.repository.AuditEngagementRepository;
import com.kashi.grc.audit.repository.AuditTestInstanceRepository;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.document.repository.DocumentRepository;
import com.kashi.grc.evidence.domain.EvidenceLink;
import com.kashi.grc.evidence.domain.EvidenceRecord;
import com.kashi.grc.evidence.domain.EvidenceRequest;
import com.kashi.grc.evidence.repository.EvidenceLinkRepository;
import com.kashi.grc.evidence.repository.EvidenceRecordRepository;
import com.kashi.grc.evidence.repository.EvidenceRequestRepository;
import com.kashi.grc.evidence.spi.EvidenceTargetAccess;
import com.kashi.grc.ucf.domain.CommonControl;
import com.kashi.grc.ucf.domain.CommonControlMapping;
import com.kashi.grc.ucf.repository.CommonControlMappingRepository;
import com.kashi.grc.ucf.repository.CommonControlRepository;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.usermanagement.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The evidence library ("Documents").
 *
 * A request's versions are EvidenceRecords uploaded against it; this service
 * never stores a file. It keeps the request's derived state (status, last
 * version, next due date) in step with those versions, answers the library
 * views, and owns the per-engagement review of library evidence.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvidenceRequestService {

    public static final String ENTITY_TYPE = "EVIDENCE_REQUEST";

    private static final Set<EvidenceLink.Status> LIVE = EnumSet.of(
            EvidenceLink.Status.PENDING_REVIEW, EvidenceLink.Status.ACCEPTED, EvidenceLink.Status.AUTOMATION_VERIFIED);

    private final EvidenceRequestRepository      requestRepository;
    private final EvidenceRecordRepository       recordRepository;
    private final EvidenceLinkRepository         linkRepository;
    private final EvidenceReuseEngine            reuseEngine;
    private final EvidenceTargetAccess           targetAccess;
    private final CommonControlRepository        commonControlRepository;
    private final CommonControlMappingRepository mappingRepository;
    private final AuditControlInstanceRepository controlInstanceRepository;
    private final AuditTestInstanceRepository    testInstanceRepository;
    private final AuditEngagementRepository      engagementRepository;
    private final DocumentRepository             documentRepository;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;
    private final com.kashi.grc.evidence.repository.EvidenceVersionApprovalRepository approvalRepository;
    private final UserRepository                 userRepository;

    // ── Read ──────────────────────────────────────────────────────────────────

    /** Tenant's own request, or a platform template (tenantId NULL). */
    @Transactional(readOnly = true)
    public EvidenceRequest getReadable(Long id, Long tenantId) {
        EvidenceRequest r = requestRepository.findByIdAndIsDeletedFalse(id)
                .orElseThrow(() -> new ResourceNotFoundException("EvidenceRequest", id));
        if (r.getTenantId() != null && !r.getTenantId().equals(tenantId))
            throw new ResourceNotFoundException("EvidenceRequest", id);
        return r;
    }

    /** Only the tenant's own request — platform templates are adopted, not edited. */
    public EvidenceRequest getOwned(Long id, Long tenantId) {
        EvidenceRequest r = getReadable(id, tenantId);
        if (r.getTenantId() == null)
            throw new BusinessException("TEMPLATE_READ_ONLY",
                    "This is a KashiGuard template. Adopt it to get your own copy you can edit and upload to.");
        return r;
    }

    // ── Write ─────────────────────────────────────────────────────────────────

    @Transactional
    public EvidenceRequest create(Map<String, Object> body, Long userId, Long tenantId) {
        return create(body, userId, tenantId, false);
    }

    /**
     * platform = a KashiGuard platform user: what they create is a template
     * (tenant_id NULL, origin KASHI) every organisation can adopt.
     */
    @Transactional
    public EvidenceRequest create(Map<String, Object> body, Long userId, Long tenantId, boolean platform) {
        EvidenceRequest r = EvidenceRequest.builder()
                .tenantId(platform ? null : tenantId)
                .requestRef(platform ? String.format("KG-DOC-%02d", requestRepository.countByTenantIdIsNull() + 1) : nextRef(tenantId))
                .origin(platform ? EvidenceRequest.Origin.KASHI : EvidenceRequest.Origin.TENANT)
                .createdBy(userId)
                .updatedBy(userId)
                .build();
        apply(r, body, tenantId, true);
        recompute(r);
        return requestRepository.save(r);
    }

    @Transactional
    public EvidenceRequest update(Long id, Map<String, Object> body, Long userId, Long tenantId) {
        return update(id, body, userId, tenantId, false);
    }

    @Transactional
    public EvidenceRequest update(Long id, Map<String, Object> body, Long userId, Long tenantId, boolean platform) {
        EvidenceRequest r = platform ? getReadable(id, tenantId) : getOwned(id, tenantId);
        apply(r, body, tenantId, false);
        r.setUpdatedBy(userId);
        recompute(r);
        return requestRepository.save(r);
    }

    @Transactional
    public void delete(Long id, Long userId, Long tenantId, boolean platform) {
        EvidenceRequest r = platform ? getReadable(id, tenantId) : getOwned(id, tenantId);
        // Versions stay: they are evidence records other audits may already use.
        r.setDeleted(true);
        r.setUpdatedBy(userId);
        requestRepository.save(r);
    }

    @Transactional
    public EvidenceRequest markNotApplicable(Long id, String reason, Long userId, Long tenantId) {
        if (reason == null || reason.isBlank())
            throw new BusinessException("REASON_REQUIRED", "Say why this evidence does not apply — the reason is shown to auditors.");
        EvidenceRequest r = getOwned(id, tenantId);
        r.setNotApplicableReason(reason.trim());
        r.setUpdatedBy(userId);
        recompute(r);
        return requestRepository.save(r);
    }

    @Transactional
    public EvidenceRequest reactivate(Long id, Long userId, Long tenantId) {
        EvidenceRequest r = getOwned(id, tenantId);
        r.setNotApplicableReason(null);
        r.setUpdatedBy(userId);
        recompute(r);
        return requestRepository.save(r);
    }

    /** Copy a platform template into the tenant. Refuses a second copy of the same one. */
    @Transactional
    public EvidenceRequest adopt(Long templateId, Long userId, Long tenantId) {
        EvidenceRequest t = requestRepository.findByIdAndIsDeletedFalse(templateId)
                .orElseThrow(() -> new ResourceNotFoundException("EvidenceRequest", templateId));
        if (t.getTenantId() != null)
            throw new BusinessException("NOT_A_TEMPLATE", "Only KashiGuard templates can be adopted.");
        if (requestRepository.existsByTenantIdAndSourceTemplateIdAndIsDeletedFalse(tenantId, templateId))
            throw new BusinessException("ALREADY_ADOPTED", "You already have this document in your library.", HttpStatus.CONFLICT);
        return requestRepository.save(copyOf(t, userId, tenantId));
    }

    @Transactional
    public Map<String, Object> adoptAll(Long userId, Long tenantId) {
        int added = 0, skipped = 0;
        for (EvidenceRequest t : requestRepository.findByTenantIdIsNullAndIsDeletedFalse()) {
            if (requestRepository.existsByTenantIdAndSourceTemplateIdAndIsDeletedFalse(tenantId, t.getId())) { skipped++; continue; }
            requestRepository.save(copyOf(t, userId, tenantId));
            added++;
        }
        return Map.of("added", added, "skipped", skipped);
    }

    private EvidenceRequest copyOf(EvidenceRequest t, Long userId, Long tenantId) {
        EvidenceRequest r = EvidenceRequest.builder()
                .tenantId(tenantId)
                .requestRef(nextRef(tenantId))
                .title(t.getTitle())
                .description(t.getDescription())
                .guidance(t.getGuidance())
                .controlCode(t.getControlCode())
                .cadence(t.getCadence())
                .reminderDays(t.getReminderDays())
                .timeRule(t.getTimeRule())
                .origin(EvidenceRequest.Origin.TENANT)
                .sourceTemplateId(t.getId())
                .ownerId(userId)
                .createdBy(userId)
                .updatedBy(userId)
                .build();
        recompute(r);
        return r;
    }

    /** Applies form fields. Unknown keys are ignored; status is never taken from a form. */
    private void apply(EvidenceRequest r, Map<String, Object> b, Long tenantId, boolean creating) {
        if (b.containsKey("title") || creating) {
            String title = str(b.get("title"));
            if (title == null) throw new BusinessException("TITLE_REQUIRED", "Give the document a title.");
            r.setTitle(title.length() > 250 ? title.substring(0, 250) : title);
        }
        if (b.containsKey("description")) r.setDescription(str(b.get("description")));
        if (b.containsKey("guidance"))    r.setGuidance(str(b.get("guidance")));
        if (b.containsKey("ownerId") && r.getTenantId() != null) {
            Long owner = lng(b.get("ownerId"));
            if (owner != null) {
                User u = userRepository.findById(owner).orElse(null);
                if (u == null || !tenantId.equals(u.getTenantId()))
                    throw new BusinessException("OWNER_INVALID", "The owner must be a user in your organisation.");
            }
            r.setOwnerId(owner);
        }
        if (b.containsKey("controlCode")) r.setControlCode(validCode(str(b.get("controlCode"))));
        if (b.containsKey("approvalRequired")) {
            Object v = b.get("approvalRequired");
            r.setApprovalRequired(v != null && Boolean.parseBoolean(String.valueOf(v)) ? Boolean.TRUE : null);
        }
        if (b.containsKey("integrationCheckKey")) {
            String k = str(b.get("integrationCheckKey"));
            r.setIntegrationCheckKey(k == null ? null : (k.length() > 120 ? k.substring(0, 120) : k));
        }
        if (b.containsKey("cadence") && str(b.get("cadence")) != null)
            r.setCadence(EvidenceRequest.Cadence.valueOf(str(b.get("cadence")).toUpperCase(Locale.ROOT)));
        if (b.containsKey("timeRule") && str(b.get("timeRule")) != null)
            r.setTimeRule(EvidenceRequest.TimeRule.valueOf(str(b.get("timeRule")).toUpperCase(Locale.ROOT)));
        if (b.containsKey("reminderDays") && b.get("reminderDays") != null && !String.valueOf(b.get("reminderDays")).isBlank()) {
            int d = (int) Double.parseDouble(String.valueOf(b.get("reminderDays")));
            if (d < 0 || d > 180) throw new BusinessException("REMINDER_DAYS_INVALID", "Reminder days must be between 0 and 180.");
            r.setReminderDays(d);
        }
    }

    /** A CONTROL-level UCF code, upper-cased, or null. DOMAIN / FAMILY codes are refused. */
    private String validCode(String code) {
        if (code == null) return null;
        String c = code.trim().toUpperCase(Locale.ROOT);
        CommonControl cc = commonControlRepository.findByCode(c)
                .orElseThrow(() -> new BusinessException("CONTROL_CODE_UNKNOWN",
                        "No control " + c + " in the common control set. Use a code such as IAM-04.1."));
        if (cc.getNodeLevel() != CommonControl.NodeLevel.CONTROL)
            throw new BusinessException("CONTROL_CODE_NOT_LEAF",
                    c + " is a " + cc.getNodeLevel().name().toLowerCase(Locale.ROOT) + ", not a control. "
                            + "Pick one control under it, otherwise every version would link to every control in "
                            + c + " in every audit.");
        return c;
    }

    private String nextRef(Long tenantId) {
        return String.format("DOC-%04d", requestRepository.countByTenantId(tenantId) + 1);
    }

    // ── Derived state ─────────────────────────────────────────────────────────

    /** Recomputes status, last version, next due and version count. Does not save. */
    public void recompute(EvidenceRequest r) {
        List<EvidenceRecord> versions = r.getId() == null || r.getTenantId() == null ? List.of()
                : recordRepository.findByTenantIdAndSourceEntityTypeAndSourceEntityId(r.getTenantId(), ENTITY_TYPE, r.getId());
        // Approval required: only approved versions count.
        if (Boolean.TRUE.equals(r.getApprovalRequired()) && !versions.isEmpty()) {
            Set<Long> approved = approvedIds(r.getId());
            versions = versions.stream().filter(v -> approved.contains(v.getId())).toList();
        }
        LocalDateTime last = versions.stream().map(EvidenceRequestService::effective)
                .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
        r.setVersionCount(versions.size());
        r.setLastVersionAt(last);
        r.setNextDueAt(EvidenceRequest.dueAfter(last, r.getCadence()));
        r.setStatus(statusOf(r, LocalDateTime.now()));
    }

    static EvidenceRequest.Status statusOf(EvidenceRequest r, LocalDateTime now) {
        if (r.getNotApplicableReason() != null) return EvidenceRequest.Status.NOT_APPLICABLE;
        if (r.getLastVersionAt() == null)       return EvidenceRequest.Status.NEEDS_DOCUMENT;
        LocalDateTime due = r.getNextDueAt();
        if (due == null)                         return EvidenceRequest.Status.OK;
        if (now.isAfter(due))                    return EvidenceRequest.Status.EXPIRED;
        int days = r.getReminderDays() == null ? 14 : r.getReminderDays();
        if (now.isAfter(due.minusDays(days)))    return EvidenceRequest.Status.DUE_SOON;
        return EvidenceRequest.Status.OK;
    }

    /** When a version was true: its effective date (validFrom), else when it was collected or uploaded. */
    static LocalDateTime effective(EvidenceRecord e) {
        return e.getValidFrom() != null ? e.getValidFrom()
                : e.getCollectedAt() != null ? e.getCollectedAt()
                : e.getUploadedAt() != null ? e.getUploadedAt() : e.getCreatedAt();
    }

    @Transactional
    public void recomputeAndSave(Long requestId) {
        requestRepository.findByIdAndIsDeletedFalse(requestId).ifPresent(r -> {
            recompute(r);
            requestRepository.save(r);
        });
    }

    // ── Save to library ───────────────────────────────────────────────────────

    /**
     * Turn a one-off upload into a version of this document. The file was
     * uploaded to a control in one audit; saving it here makes it a library
     * version, so it reaches every other open audit that asks for the
     * document's control, and it is due again on the document's cadence. The
     * link to the control it was uploaded to is kept.
     */
    @Transactional
    public Map<String, Object> saveFromDocument(Long id, Long documentId, Long userId, Long tenantId) {
        EvidenceRequest r = getOwned(id, tenantId);
        targetAccess.requireCanAttach(ENTITY_TYPE, id, userId);
        EvidenceRecord e = recordRepository.findFirstByTenantIdAndFileUrl(tenantId, String.valueOf(documentId))
                .orElseThrow(() -> new BusinessException("FILE_NOT_EVIDENCE",
                        "That file is not registered as evidence. Upload it to a control or the document first."));
        if (e.getCollectionType() == EvidenceRecord.CollectionType.AUTOMATED)
            throw new BusinessException("AUTOMATED_EVIDENCE", "Automated check results are fed in through hybrid collection, not saved by hand.");
        if (ENTITY_TYPE.equals(e.getSourceEntityType()))
            throw new BusinessException("ALREADY_IN_LIBRARY", "That file is already a version of a library document.");
        rehome(e, r, userId);
        return Map.of("versionRecordId", e.getId());
    }

    /** Make an existing record a version of r and send it through the reuse engine. */
    private void rehome(EvidenceRecord e, EvidenceRequest r, Long userId) {
        Long tenantId = r.getTenantId();
        boolean held = Boolean.TRUE.equals(r.getApprovalRequired());
        e.setSourceEntityType(ENTITY_TYPE);
        e.setSourceEntityId(r.getId());
        e.setControlTag(held ? null : r.getControlCode());
        if (e.getValidFrom() == null) e.setValidFrom(e.getUploadedAt() != null ? e.getUploadedAt() : LocalDateTime.now());
        recordRepository.save(e);
        if (!linkRepository.existsByEvidenceRecordIdAndTargetEntityTypeAndTargetEntityId(e.getId(), ENTITY_TYPE, r.getId())) {
            linkRepository.save(EvidenceLink.builder()
                    .evidenceRecordId(e.getId())
                    .targetEntityType(ENTITY_TYPE)
                    .targetEntityId(r.getId())
                    .tenantId(tenantId)
                    .status(EvidenceLink.Status.ACCEPTED)
                    .autoLinked(false)
                    .matchedTagSnapshot(r.getControlCode())
                    .linkedAt(LocalDateTime.now())
                    .linkedBy(userId)
                    .reviewedBy(userId)
                    .reviewedAt(LocalDateTime.now())
                    .build());
        }
        recompute(r);
        r.setUpdatedBy(userId);
        requestRepository.save(r);
        if (r.getControlCode() != null && !held)
            eventPublisher.publishEvent(com.kashi.grc.evidence.event.EvidenceRecordCreatedEvent.manual(e.getId(), tenantId, r.getControlCode()));
    }

    // ── Version approval ──────────────────────────────────────────────────────

    public Set<Long> approvedIds(Long requestId) {
        return approvalRepository.findByRequestId(requestId).stream()
                .filter(a -> a.getDecision() == com.kashi.grc.evidence.domain.EvidenceVersionApproval.Decision.APPROVED)
                .map(com.kashi.grc.evidence.domain.EvidenceVersionApproval::getEvidenceRecordId)
                .collect(Collectors.toSet());
    }

    /**
     * Approve or reject a version of a document that requires approval. The
     * approver is never the uploader. Approving releases the version: it is
     * tagged with the document's code and sent through the reuse engine.
     */
    @Transactional
    public Map<String, Object> decideVersion(Long id, Long recordId, boolean approve, String note, Long userId, Long tenantId) {
        EvidenceRequest r = getOwned(id, tenantId);
        if (!Boolean.TRUE.equals(r.getApprovalRequired()))
            throw new BusinessException("APPROVAL_NOT_REQUIRED", "This document's versions do not need approval.");
        EvidenceRecord e = recordRepository.findByIdAndTenantId(recordId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("EvidenceRecord", recordId));
        if (!ENTITY_TYPE.equals(e.getSourceEntityType()) || !id.equals(e.getSourceEntityId()))
            throw new BusinessException("VERSION_MISMATCH", "That file is not a version of this document.");
        if (Objects.equals(e.getUploadedBy(), userId))
            throw new BusinessException("SELF_APPROVAL", "You uploaded this version — someone else has to approve it.", HttpStatus.FORBIDDEN);
        if (approvalRepository.findByEvidenceRecordId(recordId).isPresent())
            throw new BusinessException("ALREADY_DECIDED", "This version was already approved or rejected.");
        if (!approve && (note == null || note.isBlank()))
            throw new BusinessException("REASON_REQUIRED", "Say why the version is rejected.");
        approvalRepository.save(com.kashi.grc.evidence.domain.EvidenceVersionApproval.builder()
                .tenantId(tenantId).requestId(id).evidenceRecordId(recordId)
                .decision(approve ? com.kashi.grc.evidence.domain.EvidenceVersionApproval.Decision.APPROVED
                                  : com.kashi.grc.evidence.domain.EvidenceVersionApproval.Decision.REJECTED)
                .decidedBy(userId).decidedAt(LocalDateTime.now()).note(note == null || note.isBlank() ? null : note.trim())
                .build());
        if (approve && r.getControlCode() != null) {
            e.setControlTag(r.getControlCode());
            recordRepository.save(e);
            eventPublisher.publishEvent(com.kashi.grc.evidence.event.EvidenceRecordCreatedEvent.manual(e.getId(), tenantId, r.getControlCode()));
        }
        recompute(r);
        r.setUpdatedBy(userId);
        requestRepository.save(r);
        return Map.of("recordId", recordId, "decision", approve ? "APPROVED" : "REJECTED");
    }

    // ── Suggested documents ───────────────────────────────────────────────────

    /**
     * Evidence the organisation already uploads to audits, grouped by control,
     * for controls that have no library document yet — each a document worth
     * creating. Only control-level codes are suggested (see validCode).
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> suggestions(Long tenantId) {
        Set<String> covered = requestRepository.findByTenantIdAndIsDeletedFalse(tenantId).stream()
                .map(EvidenceRequest::getControlCode).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<String, List<EvidenceRecord>> byCode = new TreeMap<>();
        for (EvidenceRecord e : recordRepository.findByTenantId(tenantId)) {
            if (e.getControlTag() == null || e.getCollectionType() == EvidenceRecord.CollectionType.AUTOMATED) continue;
            if (ENTITY_TYPE.equals(e.getSourceEntityType())) continue;
            String code = e.getControlTag().trim().toUpperCase(Locale.ROOT);
            if (covered.contains(code)) continue;
            byCode.computeIfAbsent(code, k -> new ArrayList<>()).add(e);
        }
        if (byCode.isEmpty()) return List.of();
        Map<String, CommonControl> controls = commonControlRepository.findByCodeIn(new ArrayList<>(byCode.keySet())).stream()
                .filter(c -> c.getNodeLevel() == CommonControl.NodeLevel.CONTROL)
                .collect(Collectors.toMap(CommonControl::getCode, Function.identity(), (a, b) -> a));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, List<EvidenceRecord>> en : byCode.entrySet()) {
            CommonControl cc = controls.get(en.getKey());
            if (cc == null) continue;
            EvidenceRecord latest = en.getValue().stream()
                    .max(Comparator.comparing(EvidenceRequestService::effective, Comparator.nullsFirst(Comparator.naturalOrder()))).orElse(null);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("controlCode", en.getKey());
            m.put("title", cc.getTitle());
            m.put("fileCount", en.getValue().size());
            m.put("latestFileName", latest == null ? null : latest.getFileName());
            m.put("latestRecordId", latest == null ? null : latest.getId());
            m.put("latestAt", latest == null || effective(latest) == null ? null : effective(latest).toLocalDate());
            out.add(m);
        }
        out.sort(Comparator.comparing((Map<String, Object> m) -> (Integer) m.get("fileCount")).reversed());
        return out;
    }

    /** Create the suggested document, owned by the caller, with the latest file as its first version. */
    @Transactional
    public EvidenceRequest createFromSuggestion(String code, Long userId, Long tenantId) {
        Map<String, Object> s = suggestions(tenantId).stream()
                .filter(m -> code.equalsIgnoreCase(String.valueOf(m.get("controlCode"))))
                .findFirst()
                .orElseThrow(() -> new BusinessException("NO_SUGGESTION",
                        "There is no suggestion for " + code + " any more — a document may already exist for it."));
        Map<String, Object> body = new HashMap<>();
        body.put("title", s.get("title"));
        body.put("controlCode", s.get("controlCode"));
        body.put("ownerId", userId);
        body.put("cadence", "ANNUAL");
        body.put("description", "Created from evidence already uploaded to audits for " + s.get("controlCode") + ".");
        EvidenceRequest r = create(body, userId, tenantId);
        Long latest = (Long) s.get("latestRecordId");
        if (latest != null) recordRepository.findByIdAndTenantId(latest, tenantId).ifPresent(e -> rehome(e, r, userId));
        return r;
    }

    // ── A test's evidence needed ──────────────────────────────────────────────

    /**
     * Resolve a mapped request to the one this tenant uses: its own request as
     * is, a platform template as the tenant's adopted copy (or null if not
     * adopted — the tenant still needs it).
     */
    @Transactional(readOnly = true)
    public Map<Long, EvidenceRequest> resolveForTenant(Collection<Long> requestIds, Long tenantId) {
        Map<Long, EvidenceRequest> out = new LinkedHashMap<>();
        List<EvidenceRequest> mapped = requestRepository.findAllById(requestIds);
        List<Long> templateIds = new ArrayList<>();
        for (EvidenceRequest r : mapped) {
            if (r.isDeleted()) continue;
            if (r.getTenantId() == null) templateIds.add(r.getId());
            else if (r.getTenantId().equals(tenantId)) out.put(r.getId(), r);
        }
        Map<Long, EvidenceRequest> copies = templateIds.isEmpty() ? Map.of()
                : requestRepository.findByTenantIdAndSourceTemplateIdInAndIsDeletedFalse(tenantId, templateIds).stream()
                    .collect(Collectors.toMap(EvidenceRequest::getSourceTemplateId, Function.identity(), (a, b) -> a));
        for (Long t : templateIds) out.put(t, copies.get(t));
        return out;
    }

    /**
     * "Evidence needed" on a test in an engagement: every document the library
     * test relies on, its status, and whether a version has reached this test.
     * Ready when every applicable document has a current version.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> evidenceNeeded(Long testInstanceId, Collection<Long> mappedRequestIds, Long tenantId) {
        Map<Long, EvidenceRequest> resolved = resolveForTenant(mappedRequestIds, tenantId);
        Map<Long, EvidenceLink> linkByRecord = linkRepository
                .findByTargetEntityTypeAndTargetEntityIdAndTenantId("AUDIT_TEST_INSTANCE", testInstanceId, tenantId)
                .stream().collect(Collectors.toMap(EvidenceLink::getEvidenceRecordId, Function.identity(), (a, b) -> a));
        List<EvidenceRequest> templates = requestRepository.findAllById(
                resolved.entrySet().stream().filter(en -> en.getValue() == null).map(Map.Entry::getKey).toList());
        Map<Long, EvidenceRequest> templateById = templates.stream().collect(Collectors.toMap(EvidenceRequest::getId, Function.identity()));

        List<Map<String, Object>> rows = new ArrayList<>();
        boolean ready = true;
        int applicable = 0;
        for (Map.Entry<Long, EvidenceRequest> en : resolved.entrySet()) {
            EvidenceRequest r = en.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            if (r == null) {
                EvidenceRequest t = templateById.get(en.getKey());
                m.put("templateId", en.getKey());
                m.put("title", t == null ? "Document template" : t.getTitle());
                m.put("controlCode", t == null ? null : t.getControlCode());
                m.put("status", "NOT_ADOPTED");
                ready = false;
                applicable++;
                rows.add(m);
                continue;
            }
            m.put("requestId", r.getId());
            m.put("requestRef", r.getRequestRef());
            m.put("title", r.getTitle());
            m.put("controlCode", r.getControlCode());
            m.put("status", r.getStatus().name());
            EvidenceLink link = null;
            for (EvidenceRecord v : recordRepository.findByTenantIdAndSourceEntityTypeAndSourceEntityId(tenantId, ENTITY_TYPE, r.getId())) {
                EvidenceLink l = linkByRecord.get(v.getId());
                if (l != null && (link == null || LIVE.contains(l.getStatus()))) link = l;
            }
            m.put("linkStatus", link == null ? null : link.getStatus().name());
            if (r.getStatus() != EvidenceRequest.Status.NOT_APPLICABLE) {
                applicable++;
                if (r.getStatus() != EvidenceRequest.Status.OK && r.getStatus() != EvidenceRequest.Status.DUE_SOON) ready = false;
            }
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("readiness", rows.isEmpty() ? null : (ready ? "READY" : "NEEDS_DOCUMENT"));
        out.put("applicable", applicable);
        out.put("documents", rows);
        return out;
    }

    // ── Versions ──────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> versions(Long id, Long tenantId) {
        EvidenceRequest r = getReadable(id, tenantId);
        if (r.getTenantId() == null) return List.of();
        List<EvidenceRecord> list = new ArrayList<>(
                recordRepository.findByTenantIdAndSourceEntityTypeAndSourceEntityId(tenantId, ENTITY_TYPE, id));
        list.sort(Comparator.comparing(EvidenceRequestService::effective, Comparator.nullsLast(Comparator.reverseOrder())));

        Map<Long, String> names = names(list.stream().map(EvidenceRecord::getUploadedBy).collect(Collectors.toSet()));
        Map<Long, com.kashi.grc.evidence.domain.EvidenceVersionApproval> approvals = approvalRepository.findByRequestId(id).stream()
                .collect(Collectors.toMap(com.kashi.grc.evidence.domain.EvidenceVersionApproval::getEvidenceRecordId, Function.identity(), (a, b) -> a));
        List<Map<String, Object>> out = new ArrayList<>();
        boolean first = true;
        for (EvidenceRecord e : list) {
            List<EvidenceLink> links = linkRepository.findByEvidenceRecordIdAndTenantId(e.getId(), tenantId);
            long audits = links.stream()
                    .filter(l -> !ENTITY_TYPE.equals(l.getTargetEntityType()))
                    .filter(l -> LIVE.contains(l.getStatus()))
                    .count();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.getId());
            m.put("title", e.getTitle());
            m.put("fileName", e.getFileName());
            m.put("documentId", e.getFileUrl());
            m.put("effectiveDate", effective(e) == null ? null : effective(e).toLocalDate());
            m.put("uploadedAt", e.getUploadedAt());
            m.put("uploadedBy", e.getUploadedBy());
            m.put("uploadedByName", names.get(e.getUploadedBy()));
            m.put("collectionType", e.getCollectionType() == null ? null : e.getCollectionType().name());
            m.put("sha256", sha256(e));
            m.put("linkCount", audits);
            m.put("current", first);
            m.put("approval", approvals.containsKey(e.getId()) ? approvals.get(e.getId()).getDecision().name()
                    : Boolean.TRUE.equals(r.getApprovalRequired()) ? "PENDING" : null);
            m.put("approvalNote", approvals.containsKey(e.getId()) ? approvals.get(e.getId()).getNote() : null);
            out.add(m);
            first = false;
        }
        return out;
    }

    /**
     * Set when a version was true ("the Q3 review, signed 30 Sep") — not when it
     * was uploaded. Drives the request's due date and the audit-period check.
     */
    @Transactional
    public Map<String, Object> setEffectiveDate(Long id, Long recordId, String date, Long userId, Long tenantId) {
        EvidenceRequest r = getOwned(id, tenantId);
        EvidenceRecord e = recordRepository.findByIdAndTenantId(recordId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("EvidenceRecord", recordId));
        if (!ENTITY_TYPE.equals(e.getSourceEntityType()) || !id.equals(e.getSourceEntityId()))
            throw new BusinessException("VERSION_MISMATCH", "That file is not a version of this document.");
        if (date == null || date.isBlank()) throw new BusinessException("DATE_REQUIRED", "Give the date the document was true.");
        LocalDate d = LocalDate.parse(date.substring(0, 10));
        if (d.isAfter(LocalDate.now()))
            throw new BusinessException("DATE_IN_FUTURE", "A document cannot be effective in the future.");
        e.setValidFrom(d.atStartOfDay());
        recordRepository.save(e);
        recompute(r);
        r.setUpdatedBy(userId);
        requestRepository.save(r);
        return Map.of("id", e.getId(), "effectiveDate", d);
    }

    private String sha256(EvidenceRecord e) {
        if (e.getFileUrl() == null) return null;
        try {
            return documentRepository.findById(Long.parseLong(e.getFileUrl()))
                    .map(d -> d.getChecksumSha256()).orElse(null);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    // ── Where it is used ──────────────────────────────────────────────────────

    /** linked-audits: every control / test in an engagement that a version of this request reached. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> linkedAudits(Long id, Long tenantId) {
        EvidenceRequest r = getReadable(id, tenantId);
        if (r.getTenantId() == null) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        Map<Long, AuditEngagement> engagements = new HashMap<>();
        for (EvidenceRecord e : recordRepository.findByTenantIdAndSourceEntityTypeAndSourceEntityId(tenantId, ENTITY_TYPE, id)) {
            LocalDate eff = effective(e) == null ? null : effective(e).toLocalDate();
            for (EvidenceLink l : linkRepository.findByEvidenceRecordIdAndTenantId(e.getId(), tenantId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                Long engagementId;
                if ("AUDIT_CONTROL_INSTANCE".equals(l.getTargetEntityType())) {
                    AuditControlInstance c = controlInstanceRepository.findById(l.getTargetEntityId()).orElse(null);
                    if (c == null) continue;
                    engagementId = c.getEngagementId();
                    m.put("id", c.getId());
                    m.put("ref", c.getControlCodeSnapshot());
                    m.put("title", c.getControlNameSnapshot());
                    m.put("navEntityType", "audit_control_instance");
                } else if ("AUDIT_TEST_INSTANCE".equals(l.getTargetEntityType())) {
                    AuditTestInstance t = testInstanceRepository.findById(l.getTargetEntityId()).orElse(null);
                    if (t == null) continue;
                    engagementId = t.getEngagementId();
                    m.put("id", t.getId());
                    m.put("ref", t.getTestRefSnapshot());
                    m.put("title", t.getTestNameSnapshot());
                    m.put("navEntityType", "audit_test_instance");
                } else {
                    continue;
                }
                AuditEngagement eng = engagementId == null ? null
                        : engagements.computeIfAbsent(engagementId, k -> engagementRepository.findById(k).orElse(null));
                m.put("status", reviewLabel(l.getStatus()));
                m.put("badge", eff == null ? null : "Version of " + eff);
                m.put("linkNote", eng == null ? null : eng.getName() + (eng.getEngagementRef() == null ? "" : " · " + eng.getEngagementRef()));
                out.add(m);
            }
        }
        return out;
    }

    /** linked-citations: the framework clauses the request's code is mapped to. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> linkedCitations(Long id, Long tenantId) {
        EvidenceRequest r = getReadable(id, tenantId);
        if (r.getControlCode() == null) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        int i = 0;
        for (CommonControlMapping mp : mappingRepository.findByCommonControlCodeAndActiveTrue(r.getControlCode())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ++i);
            m.put("ref", mp.getFrameworkRef() + " " + mp.getCitation());
            m.put("title", mp.getCitationTitle());
            m.put("badge", mp.getRelationship() == null ? null : mp.getRelationship().name().replace('_', ' '));
            out.add(m);
        }
        return out;
    }

    /**
     * The library documents a control instance asks for: requests whose code is
     * in the control's matched tags, with the version that counts for this
     * control and that link's review status.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> forControlInstance(Long controlInstanceId, Long tenantId) {
        AuditControlInstance c = controlInstanceRepository.findById(controlInstanceId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditControlInstance", controlInstanceId));
        if (!tenantId.equals(c.getTenantId())) throw new ResourceNotFoundException("AuditControlInstance", controlInstanceId);
        Set<String> codes = new LinkedHashSet<>();
        if (c.getMatchedTagsSnapshot() != null)
            for (String s : c.getMatchedTagsSnapshot().split(",")) if (!s.isBlank()) codes.add(s.trim().toUpperCase(Locale.ROOT));
        if (c.getControlTagSnapshot() != null) codes.add(c.getControlTagSnapshot().trim().toUpperCase(Locale.ROOT));
        if (codes.isEmpty()) return List.of();

        Map<Long, EvidenceLink> linkByRecord = linkRepository
                .findByTargetEntityTypeAndTargetEntityIdAndTenantId("AUDIT_CONTROL_INSTANCE", controlInstanceId, tenantId)
                .stream().collect(Collectors.toMap(EvidenceLink::getEvidenceRecordId, Function.identity(), (a, b) -> a));
        Map<Long, String> owners = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (EvidenceRequest r : requestRepository.findByTenantIdAndControlCodeInAndIsDeletedFalse(tenantId, codes)) {
            List<EvidenceRecord> versions = new ArrayList<>(
                    recordRepository.findByTenantIdAndSourceEntityTypeAndSourceEntityId(tenantId, ENTITY_TYPE, r.getId()));
            versions.sort(Comparator.comparing(EvidenceRequestService::effective, Comparator.nullsLast(Comparator.reverseOrder())));
            EvidenceRecord linked = versions.stream().filter(v -> linkByRecord.containsKey(v.getId())).findFirst().orElse(null);
            EvidenceLink link = linked == null ? null : linkByRecord.get(linked.getId());
            if (r.getOwnerId() != null && !owners.containsKey(r.getOwnerId()))
                owners.putAll(names(Set.of(r.getOwnerId())));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("requestId", r.getId());
            m.put("requestRef", r.getRequestRef());
            m.put("title", r.getTitle());
            m.put("controlCode", r.getControlCode());
            m.put("status", r.getStatus().name());
            m.put("cadence", r.getCadence().name());
            m.put("timeRule", r.getTimeRule().name());
            m.put("ownerName", owners.get(r.getOwnerId()));
            m.put("versionCount", versions.size());
            m.put("linkedRecordId", linked == null ? null : linked.getId());
            m.put("linkedVersionDate", linked == null || effective(linked) == null ? null : effective(linked).toLocalDate());
            m.put("linkId", link == null ? null : link.getId());
            m.put("linkStatus", link == null ? null : link.getStatus().name());
            m.put("notApplicableReason", r.getNotApplicableReason());
            out.add(m);
        }
        return out;
    }

    /**
     * Accept every library version still pending review in one engagement —
     * the bulk half of per-engagement review. Each link goes through the same
     * reviewer check as accepting it one at a time; links the caller may not
     * review are skipped and counted.
     */
    @Transactional
    public Map<String, Object> acceptLibraryEvidence(Long engagementId, Long userId, Long tenantId) {
        AuditEngagement e = engagementRepository.findById(engagementId)
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", engagementId));
        if (!tenantId.equals(e.getTenantId())) throw new ResourceNotFoundException("AuditEngagement", engagementId);

        List<EvidenceLink> pending = new ArrayList<>();
        for (AuditControlInstance c : controlInstanceRepository.findByEngagementId(engagementId))
            pending.addAll(linkRepository.findByTargetEntityTypeAndTargetEntityIdAndTenantId("AUDIT_CONTROL_INSTANCE", c.getId(), tenantId));
        for (AuditTestInstance t : testInstanceRepository.findByEngagementIdOrderByTestNameSnapshotAsc(engagementId))
            pending.addAll(linkRepository.findByTargetEntityTypeAndTargetEntityIdAndTenantId("AUDIT_TEST_INSTANCE", t.getId(), tenantId));
        pending.removeIf(l -> l.getStatus() != EvidenceLink.Status.PENDING_REVIEW);

        Map<Long, EvidenceRecord> records = recordRepository.findAllById(
                pending.stream().map(EvidenceLink::getEvidenceRecordId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(EvidenceRecord::getId, Function.identity()));

        int accepted = 0, skipped = 0;
        for (EvidenceLink l : pending) {
            EvidenceRecord rec = records.get(l.getEvidenceRecordId());
            if (rec == null || !ENTITY_TYPE.equals(rec.getSourceEntityType())) continue;
            try {
                targetAccess.requireCanReview(l.getTargetEntityType(), l.getTargetEntityId(), userId);
            } catch (BusinessException denied) {
                skipped++;
                continue;
            }
            reuseEngine.acceptLink(l.getId(), userId, "Library evidence accepted for this engagement", tenantId);
            accepted++;
        }
        return Map.of("accepted", accepted, "skipped", skipped);
    }

    /**
     * History tab: the document has no workflow, so its history is its own
     * record — created, adopted, each version (with its effective date) and
     * marked not applicable. Newest first, in the generic HistoryTab shape.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> history(Long id, Long tenantId) {
        EvidenceRequest r = getReadable(id, tenantId);
        List<Map<String, Object>> out = new ArrayList<>();
        Set<Long> people = new HashSet<>();
        if (r.getTenantId() != null) {
            for (EvidenceRecord e : recordRepository.findByTenantIdAndSourceEntityTypeAndSourceEntityId(tenantId, ENTITY_TYPE, id)) {
                LocalDateTime eff = effective(e);
                out.add(event("Version uploaded", e.getUploadedAt() != null ? e.getUploadedAt() : e.getCreatedAt(), e.getUploadedBy(),
                        e.getFileName() + (eff == null ? "" : " — effective " + eff.toLocalDate())));
                people.add(e.getUploadedBy());
            }
        }
        if (r.getNotApplicableReason() != null)
            out.add(event("Marked not applicable", r.getUpdatedAt(), r.getUpdatedBy(), r.getNotApplicableReason()));
        out.add(event(r.getSourceTemplateId() != null ? "Adopted from a KashiGuard template" : "Created",
                r.getCreatedAt(), r.getCreatedBy(), null));
        people.add(r.getCreatedBy());
        people.add(r.getUpdatedBy());
        Map<Long, String> names = names(people);
        out.forEach(m -> m.put("performedByName", names.get((Long) m.get("performedBy"))));
        out.sort(Comparator.comparing((Map<String, Object> m) -> (LocalDateTime) m.get("performedAt"),
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    private static Map<String, Object> event(String action, LocalDateTime at, Long by, String remarks) {
        Map<String, Object> m = new HashMap<>();
        m.put("action", action);
        m.put("performedAt", at);
        m.put("performedBy", by);
        m.put("remarks", remarks);
        return m;
    }

    // ── Stats & reminders ─────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> stats(Long tenantId) {
        List<EvidenceRequest> all = requestRepository.findByTenantIdAndIsDeletedFalse(tenantId);
        Map<String, Long> byStatus = all.stream().collect(Collectors.groupingBy(r -> r.getStatus().name(), Collectors.counting()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", all.size());
        for (EvidenceRequest.Status s : EvidenceRequest.Status.values()) out.put(s.name(), byStatus.getOrDefault(s.name(), 0L));
        out.put("UNOWNED", all.stream().filter(r -> r.getOwnerId() == null).count());
        return out;
    }

    public Map<Long, String> names(Collection<Long> ids) {
        Map<Long, String> m = new HashMap<>();
        Set<Long> clean = ids.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        if (clean.isEmpty()) return m;
        userRepository.findAllById(clean).forEach(u -> m.put(u.getId(), u.getFullName()));
        return m;
    }

    public static String reviewLabel(EvidenceLink.Status s) {
        if (s == null) return null;
        return switch (s) {
            case PENDING_REVIEW      -> "Awaiting review";
            case ACCEPTED            -> "Accepted";
            case REJECTED            -> "Rejected";
            case EXPIRED             -> "Expired";
            case AUTOMATION_VERIFIED -> "Verified";
        };
    }

    private static String str(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static Long lng(Object o) {
        String s = str(o);
        return s == null ? null : (long) Double.parseDouble(s);
    }
}
