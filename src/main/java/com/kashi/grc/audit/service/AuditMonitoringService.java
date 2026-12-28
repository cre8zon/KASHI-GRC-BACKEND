package com.kashi.grc.audit.service;

import com.kashi.grc.audit.domain.AuditControlInstance;
import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.domain.AuditTestInstance;
import com.kashi.grc.audit.repository.AuditControlInstanceRepository;
import com.kashi.grc.audit.repository.AuditControlInstanceTestMappingRepository;
import com.kashi.grc.audit.repository.AuditEngagementRepository;
import com.kashi.grc.audit.repository.AuditTestInstanceRepository;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.document.repository.DocumentRepository;
import com.kashi.grc.evidence.domain.EvidenceLink;
import com.kashi.grc.evidence.domain.EvidenceRecord;
import com.kashi.grc.evidence.repository.EvidenceLinkRepository;
import com.kashi.grc.evidence.repository.EvidenceRecordRepository;
import com.kashi.grc.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Round 5 — live monitoring on engagements.
 *
 *   drift       an automated check fails after the control it tests was
 *               concluded effective, while the engagement is still open: the
 *               control is flagged "Drift since conclusion" and its auditor is
 *               told. The conclusion itself is never changed automatically.
 *   monitoring  per engagement: every automated test with its current result
 *               and last run, and every control with open drift.
 *   appendix    the evidence each control relied on, with each file's SHA-256,
 *               for the report.
 *   effectiveness  design and operating results recorded separately.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuditMonitoringService {

    private static final Set<AuditEngagement.Status> OPEN = EnumSet.of(
            AuditEngagement.Status.PLANNING, AuditEngagement.Status.FIELDWORK,
            AuditEngagement.Status.EVIDENCE_REVIEW, AuditEngagement.Status.DRAFT_REPORT,
            AuditEngagement.Status.MANAGEMENT_RESPONSE);
    private static final Set<EvidenceLink.Status> LIVE = EnumSet.of(
            EvidenceLink.Status.PENDING_REVIEW, EvidenceLink.Status.ACCEPTED, EvidenceLink.Status.AUTOMATION_VERIFIED);

    private final AuditControlInstanceRepository            controlRepo;
    private final AuditTestInstanceRepository               testRepo;
    private final AuditControlInstanceTestMappingRepository mappingRepo;
    private final AuditEngagementRepository                 engagementRepo;
    private final EvidenceLinkRepository                    linkRepo;
    private final EvidenceRecordRepository                  recordRepo;
    private final DocumentRepository                        documentRepo;
    private final NotificationService                       notificationService;
    private final com.kashi.grc.audit.repository.AuditTestRunRepository runRepo;
    private final com.kashi.grc.evidence.repository.EvidenceRequestRepository requestRepo;

    // ── Drift ────────────────────────────────────────────────────────────────

    /** Called after an automated result reached a test instance. Safe to call for any result. */
    @Transactional
    public void onAutomatedResult(Long testInstanceId, boolean isPass, String summary) {
        if (isPass || testInstanceId == null) return;
        AuditTestInstance t = testRepo.findById(testInstanceId).orElse(null);
        if (t == null) return;
        AuditEngagement e = engagementRepo.findById(t.getEngagementId()).orElse(null);
        if (e == null || !OPEN.contains(e.getStatus())) return;
        for (Long cid : mappingRepo.findControlInstanceIdsByTestInstanceId(testInstanceId)) {
            AuditControlInstance c = controlRepo.findById(cid).orElse(null);
            if (c == null || c.getDriftDetectedAt() != null) continue;
            boolean concludedPositive = c.getTestResult() == AuditControlInstance.TestResult.EFFECTIVE
                    || c.getTestResult() == AuditControlInstance.TestResult.PARTIALLY_EFFECTIVE;
            if (!concludedPositive || c.getTestedAt() == null) continue;
            c.setDriftDetectedAt(LocalDateTime.now());
            c.setDriftNote(t.getTestNameSnapshot() + " failed"
                    + (summary == null || summary.isBlank() ? "" : ": " + (summary.length() > 400 ? summary.substring(0, 400) : summary)));
            c.setDriftAcknowledgedAt(null);
            c.setDriftAcknowledgedBy(null);
            c.setDriftAckNote(null);
            controlRepo.save(c);
            Long notify = c.getAssignedAuditorId() != null ? c.getAssignedAuditorId() : e.getLeadAuditorId();
            if (notify != null) {
                notificationService.send(notify, "AUDIT_CONTROL_DRIFT",
                        "Drift on " + c.getControlCodeSnapshot() + " in '" + e.getName() + "': " + c.getDriftNote()
                                + ". You concluded it effective — review whether the conclusion still holds.",
                        "AUDIT_CONTROL_INSTANCE", c.getId());
            }
            log.info("[AUDIT-DRIFT] Flagged | control={} | test={} | engagement={}", c.getId(), t.getId(), e.getId());
        }
    }

    /** The auditor has looked at the drift and keeps the conclusion — a reason is required. */
    @Transactional
    public Map<String, Object> acknowledgeDrift(AuditControlInstance c, String note, Long userId) {
        if (c.getDriftDetectedAt() == null) throw new BusinessException("NO_DRIFT", "There is no drift on this control.");
        if (note == null || note.isBlank())
            throw new BusinessException("REASON_REQUIRED", "Say why the conclusion still holds — the report quotes it.");
        c.setDriftAcknowledgedAt(LocalDateTime.now());
        c.setDriftAcknowledgedBy(userId);
        c.setDriftAckNote(note.trim());
        controlRepo.save(c);
        return driftView(c);
    }

    public static Map<String, Object> driftView(AuditControlInstance c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("driftDetectedAt", c.getDriftDetectedAt());
        m.put("driftNote", c.getDriftNote());
        m.put("driftAcknowledgedAt", c.getDriftAcknowledgedAt());
        m.put("driftAcknowledgedBy", c.getDriftAcknowledgedBy());
        m.put("driftAckNote", c.getDriftAckNote());
        return m;
    }

    // ── Effectiveness split ──────────────────────────────────────────────────

    @Transactional
    public Map<String, Object> setEffectiveness(AuditControlInstance c, String design, String operating) {
        c.setDesignResult(parse(design));
        c.setOperatingResult(parse(operating));
        controlRepo.save(c);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("designResult", c.getDesignResult() == null ? null : c.getDesignResult().name());
        m.put("operatingResult", c.getOperatingResult() == null ? null : c.getOperatingResult().name());
        return m;
    }

    private static AuditControlInstance.TestResult parse(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            AuditControlInstance.TestResult r = AuditControlInstance.TestResult.valueOf(v.trim().toUpperCase(Locale.ROOT));
            if (r == AuditControlInstance.TestResult.NOT_TESTED) return null;
            return r;
        } catch (IllegalArgumentException e) {
            throw new BusinessException("RESULT_INVALID", "Use Effective, Partially effective, Ineffective or Not applicable.");
        }
    }

    // ── Engagement monitoring ────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> monitoring(AuditEngagement e) {
        List<Map<String, Object>> checks = new ArrayList<>();
        int passing = 0, failing = 0, notRun = 0;
        for (AuditTestInstance t : testRepo.findByEngagementIdOrderByTestNameSnapshotAsc(e.getId())) {
            if (t.getAutomationKeySnapshot() == null || t.getAutomationKeySnapshot().isBlank()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("testInstanceId", t.getId());
            m.put("testRef", t.getTestRefSnapshot());
            m.put("testName", t.getTestNameSnapshot());
            m.put("checkKey", t.getAutomationKeySnapshot());
            m.put("result", t.getTestResult() == null ? null : t.getTestResult().name());
            m.put("lastRunAt", t.getAutomationRunAt() != null ? t.getAutomationRunAt() : t.getRunAt());
            checks.add(m);
            if (t.getTestResult() == AuditTestInstance.TestResult.PASS) passing++;
            else if (t.getTestResult() == AuditTestInstance.TestResult.FAIL) failing++;
            else notRun++;
        }
        List<Map<String, Object>> drift = new ArrayList<>();
        for (AuditControlInstance c : controlRepo.findByEngagementId(e.getId())) {
            if (c.getDriftDetectedAt() == null) continue;
            Map<String, Object> m = new LinkedHashMap<>(driftView(c));
            m.put("controlInstanceId", c.getId());
            m.put("controlCode", c.getControlCodeSnapshot());
            m.put("controlName", c.getControlNameSnapshot());
            m.put("testResult", c.getTestResult() == null ? null : c.getTestResult().name());
            drift.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("open", OPEN.contains(e.getStatus()));
        out.put("automatedCount", checks.size());
        out.put("passing", passing);
        out.put("failing", failing);
        out.put("notRun", notRun);
        out.put("checks", checks);
        out.put("drift", drift);
        out.put("openDrift", drift.stream().filter(d -> d.get("driftAcknowledgedAt") == null).count());
        return out;
    }

    // ── Organisation-wide monitoring ──────────────────────────────────────────

    /**
     * Every open engagement of the tenant in one view: automated checks passing
     * and failing, open drift, conclusions waiting for review, plus the
     * evidence-library documents that are expired or due soon.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> organisation(Long tenantId) {
        List<Map<String, Object>> engagements = new ArrayList<>();
        List<Map<String, Object>> failingChecks = new ArrayList<>();
        List<Map<String, Object>> openDrift = new ArrayList<>();
        int passing = 0, failing = 0, notRun = 0, pendingReview = 0;
        for (AuditEngagement e : engagementRepo.findByTenantId(tenantId)) {
            if (!OPEN.contains(e.getStatus())) continue;
            Map<String, Object> m = monitoring(e);
            int p = (int) m.get("passing"), f = (int) m.get("failing"), n = (int) m.get("notRun");
            passing += p; failing += f; notRun += n;
            long unreviewed = controlRepo.findByEngagementId(e.getId()).stream()
                    .filter(c -> c.getTestResult() != null && c.getTestResult() != AuditControlInstance.TestResult.NOT_TESTED)
                    .filter(c -> c.getReviewedBy() == null).count();
            pendingReview += unreviewed;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("engagementId", e.getId());
            row.put("engagementRef", e.getEngagementRef());
            row.put("name", e.getName());
            row.put("status", e.getStatus().name());
            row.put("auditKind", e.getAuditKind() == null ? null : e.getAuditKind().name());
            row.put("automatedCount", m.get("automatedCount"));
            row.put("passing", p);
            row.put("failing", f);
            row.put("notRun", n);
            row.put("openDrift", m.get("openDrift"));
            row.put("unreviewedControls", unreviewed);
            row.put("reviewSignoffRequired", Boolean.TRUE.equals(e.getReviewSignoffRequired()));
            engagements.add(row);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> checks = (List<Map<String, Object>>) m.get("checks");
            for (Map<String, Object> c : checks) {
                if (!"FAIL".equals(c.get("result"))) continue;
                Map<String, Object> x = new LinkedHashMap<>(c);
                x.put("engagementId", e.getId());
                x.put("engagementName", e.getName());
                failingChecks.add(x);
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> drift = (List<Map<String, Object>>) m.get("drift");
            for (Map<String, Object> d : drift) {
                if (d.get("driftAcknowledgedAt") != null) continue;
                Map<String, Object> x = new LinkedHashMap<>(d);
                x.put("engagementId", e.getId());
                x.put("engagementName", e.getName());
                openDrift.add(x);
            }
        }
        List<Map<String, Object>> documents = new ArrayList<>();
        for (var r : requestRepo.findByTenantIdAndIsDeletedFalse(tenantId)) {
            if (r.getStatus() != com.kashi.grc.evidence.domain.EvidenceRequest.Status.EXPIRED
                    && r.getStatus() != com.kashi.grc.evidence.domain.EvidenceRequest.Status.DUE_SOON
                    && r.getStatus() != com.kashi.grc.evidence.domain.EvidenceRequest.Status.NEEDS_DOCUMENT) continue;
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("requestId", r.getId());
            x.put("requestRef", r.getRequestRef());
            x.put("title", r.getTitle());
            x.put("status", r.getStatus().name());
            x.put("nextDueAt", r.getNextDueAt());
            x.put("ownerId", r.getOwnerId());
            documents.add(x);
        }
        documents.sort(Comparator.comparing((Map<String, Object> x) -> String.valueOf(x.get("status"))));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("openEngagements", engagements.size());
        out.put("passing", passing);
        out.put("failing", failing);
        out.put("notRun", notRun);
        out.put("openDriftCount", openDrift.size());
        out.put("pendingReview", pendingReview);
        out.put("engagements", engagements);
        out.put("failingChecks", failingChecks);
        out.put("drift", openDrift);
        out.put("documents", documents);
        return out;
    }

    // ── Evidence appendix ────────────────────────────────────────────────────

    /** Per control: the live evidence it relied on, with file name, date and SHA-256. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> evidenceAppendix(AuditEngagement e) {
        List<AuditControlInstance> controls = controlRepo.findByEngagementId(e.getId());
        List<Map<String, Object>> out = new ArrayList<>();
        for (AuditControlInstance c : controls) {
            List<EvidenceLink> links = new ArrayList<>(linkRepo.findByTargetEntityTypeAndTargetEntityIdAndTenantId(
                    "AUDIT_CONTROL_INSTANCE", c.getId(), e.getTenantId()).stream()
                    .filter(l -> LIVE.contains(l.getStatus())).toList());
            // Evidence on the samples / runs of the control's tests.
            Map<Long, String> runLabel = new HashMap<>();
            for (var m : mappingRepo.findByControlInstanceIdOrderByOrderNoAsc(c.getId())) {
                for (var run : runRepo.findByTestInstanceIdOrderByIdAsc(m.getTestInstanceId())) {
                    for (EvidenceLink l : linkRepo.findByTargetEntityTypeAndTargetEntityIdAndTenantId("AUDIT_TEST_RUN", run.getId(), e.getTenantId())) {
                        if (!LIVE.contains(l.getStatus())) continue;
                        links.add(l);
                        runLabel.put(l.getId(), run.getLabel());
                    }
                }
            }
            if (links.isEmpty() && c.getDesignResult() == null && c.getOperatingResult() == null) continue;
            Map<Long, EvidenceRecord> recs = recordRepo.findAllById(links.stream().map(EvidenceLink::getEvidenceRecordId).toList())
                    .stream().collect(Collectors.toMap(EvidenceRecord::getId, Function.identity()));
            List<Map<String, Object>> items = new ArrayList<>();
            for (EvidenceLink l : links) {
                EvidenceRecord r = recs.get(l.getEvidenceRecordId());
                if (r == null) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("title", r.getTitle());
                m.put("fileName", r.getFileName());
                m.put("kind", r.getCollectionType() == EvidenceRecord.CollectionType.AUTOMATED ? "Automated"
                        : "EVIDENCE_REQUEST".equals(r.getSourceEntityType()) ? "Library"
                        : runLabel.containsKey(l.getId()) ? "Sample: " + runLabel.get(l.getId()) : "Upload");
                LocalDateTime d = r.getValidFrom() != null ? r.getValidFrom() : r.getUploadedAt();
                m.put("date", d == null ? null : d.toLocalDate());
                m.put("status", l.getStatus().name());
                m.put("partial", Boolean.TRUE.equals(l.getPartialMatch()));
                m.put("sha256", sha(r));
                items.add(m);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("controlInstanceId", c.getId());
            row.put("controlCode", c.getControlCodeSnapshot());
            row.put("controlName", c.getControlNameSnapshot());
            row.put("testResult", c.getTestResult() == null ? null : c.getTestResult().name());
            row.put("designResult", c.getDesignResult() == null ? null : c.getDesignResult().name());
            row.put("operatingResult", c.getOperatingResult() == null ? null : c.getOperatingResult().name());
            row.put("driftNote", c.getDriftDetectedAt() == null ? null : c.getDriftNote());
            row.put("driftAckNote", c.getDriftAckNote());
            row.put("evidence", items);
            out.add(row);
        }
        return out;
    }

    private String sha(EvidenceRecord r) {
        if (r.getFileUrl() == null) return null;
        try {
            return documentRepo.findById(Long.parseLong(r.getFileUrl())).map(d -> d.getChecksumSha256()).orElse(null);
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
