package com.kashi.grc.audit.service;

import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.repository.AuditControlInstanceTestMappingRepository;
import com.kashi.grc.audit.repository.AuditEngagementRepository;
import com.kashi.grc.evidence.domain.EvidenceLink;
import com.kashi.grc.evidence.domain.EvidenceRecord;
import com.kashi.grc.evidence.repository.EvidenceLinkRepository;
import com.kashi.grc.evidence.repository.EvidenceRecordRepository;
import com.kashi.grc.integration.domain.IntegrationRun;
import com.kashi.grc.integration.repository.IntegrationRunRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The audit period, applied to evidence.
 *
 * An engagement's period (AuditEngagement.auditKind / periodStart / periodEnd)
 * decides whether a piece of evidence speaks to the period under review:
 *
 *   PERIOD          in period = dated between start and end (inclusive)
 *   POINT_IN_TIME   in period = dated on or before the as-of date (periodEnd)
 *   ROLLING         in period = dated on or after start (and before end, if set)
 *   no period set   everything counts — older engagements behave as before
 *
 * The evidence's date is when it was true, not when it was uploaded:
 * validFrom (automated runs, library versions) → collectedAt → uploadedAt → createdAt.
 */
@Service
@RequiredArgsConstructor
public class AuditPeriodService {

    public enum Position { IN_PERIOD, BEFORE_PERIOD, AFTER_PERIOD, NO_PERIOD, UNDATED }

    private static final Set<EvidenceLink.Status> LIVE = EnumSet.of(
            EvidenceLink.Status.PENDING_REVIEW, EvidenceLink.Status.ACCEPTED, EvidenceLink.Status.AUTOMATION_VERIFIED);

    private final AuditEngagementRepository                 engagementRepository;
    private final AuditControlInstanceTestMappingRepository controlTestMappingRepository;
    private final EvidenceLinkRepository                    linkRepository;
    private final EvidenceRecordRepository                  recordRepository;
    private final IntegrationRunRepository                  runRepository;

    // ── Period rules ─────────────────────────────────────────────────────────

    public static boolean hasPeriod(AuditEngagement e) {
        return e != null && e.getAuditKind() != null;
    }

    public static LocalDate evidenceDate(EvidenceRecord r) {
        if (r == null) return null;
        LocalDateTime t = r.getValidFrom() != null ? r.getValidFrom()
                : r.getCollectedAt() != null ? r.getCollectedAt()
                : r.getUploadedAt() != null ? r.getUploadedAt()
                : r.getCreatedAt();
        return t == null ? null : t.toLocalDate();
    }

    public static Position position(AuditEngagement e, LocalDate d) {
        if (!hasPeriod(e)) return Position.NO_PERIOD;
        if (d == null) return Position.UNDATED;
        LocalDate start = e.getPeriodStart(), end = e.getPeriodEnd();
        switch (e.getAuditKind()) {
            case POINT_IN_TIME:
                return end == null || !d.isAfter(end) ? Position.IN_PERIOD : Position.AFTER_PERIOD;
            case PERIOD:
            case ROLLING:
            default:
                if (start != null && d.isBefore(start)) return Position.BEFORE_PERIOD;
                if (end != null && d.isAfter(end))      return Position.AFTER_PERIOD;
                return Position.IN_PERIOD;
        }
    }

    // ── Evidence on instances ────────────────────────────────────────────────

    /** Engagement period + every link on the given targets with its position. */
    @Transactional(readOnly = true)
    public Map<String, Object> linkPositions(Long engagementId, Long tenantId, String targetType, Collection<Long> targetIds) {
        AuditEngagement e = engagementRepository.findById(engagementId).orElse(null);
        List<EvidenceLink> links = new ArrayList<>();
        for (Long id : targetIds) links.addAll(linkRepository.findByTargetEntityTypeAndTargetEntityIdAndTenantId(targetType, id, tenantId));
        Map<Long, EvidenceRecord> records = recordRepository.findAllById(
                links.stream().map(EvidenceLink::getEvidenceRecordId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(EvidenceRecord::getId, Function.identity()));

        Map<String, Object> byLink = new LinkedHashMap<>();
        for (EvidenceLink l : links) {
            LocalDate d = evidenceDate(records.get(l.getEvidenceRecordId()));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("position", position(e, d).name());
            m.put("evidenceDate", d);
            byLink.put(String.valueOf(l.getId()), m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", periodView(e));
        out.put("links", byLink);
        return out;
    }

    /**
     * For an engagement with a period: is there at least one LIVE link on the
     * control or its required tests that is not from BEFORE the period?
     *
     * Only stale evidence (dated before the period starts — last year's review
     * reused for this year) fails the check. Evidence dated after the period
     * end still counts: a Q2 review is often signed in early July, and manual
     * uploads are dated by upload until library versions carry their own
     * effective date (Round 3). The exact position is shown on every link.
     * Engagements without a period always answer true (no extra rule).
     */
    @Transactional(readOnly = true)
    public boolean hasLiveEvidenceInPeriod(Long engagementId, Long tenantId, Long controlInstanceId) {
        AuditEngagement e = engagementRepository.findById(engagementId).orElse(null);
        if (!hasPeriod(e)) return true;
        List<EvidenceLink> links = new ArrayList<>(
                linkRepository.findByTargetEntityTypeAndTargetEntityIdAndTenantId("AUDIT_CONTROL_INSTANCE", controlInstanceId, tenantId));
        for (Long testId : controlTestMappingRepository.findRequiredTestInstanceIdsByControlInstanceId(controlInstanceId))
            links.addAll(linkRepository.findByTargetEntityTypeAndTargetEntityIdAndTenantId("AUDIT_TEST_INSTANCE", testId, tenantId));
        List<EvidenceLink> live = links.stream().filter(l -> LIVE.contains(l.getStatus())).toList();
        // No live links at all: the evidence-required rule (or the auditee's
        // submission) decides — this rule is only about stale evidence.
        if (live.isEmpty()) return true;
        Map<Long, EvidenceRecord> records = recordRepository.findAllById(
                live.stream().map(EvidenceLink::getEvidenceRecordId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(EvidenceRecord::getId, Function.identity()));
        return live.stream().anyMatch(l -> position(e, evidenceDate(records.get(l.getEvidenceRecordId()))) != Position.BEFORE_PERIOD);
    }

    // ── Automated run history ────────────────────────────────────────────────

    /**
     * Every run of the test's check inside [from, to] (defaults: the engagement
     * period, or the last 90 days when the engagement has none), with the pass /
     * fail counts and the windows in which it was failing.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> runHistory(Long engagementId, Long tenantId, String checkKey, LocalDate from, LocalDate to) {
        AuditEngagement e = engagementRepository.findById(engagementId).orElse(null);
        LocalDate f = from != null ? from : hasPeriod(e) && e.getPeriodStart() != null ? e.getPeriodStart() : LocalDate.now().minusDays(90);
        LocalDate t = to   != null ? to   : hasPeriod(e) && e.getPeriodEnd()   != null ? e.getPeriodEnd()   : LocalDate.now();

        List<IntegrationRun> runs = checkKey == null ? List.of()
                : runRepository.findByTenantIdAndCheckKeyOrderByRunAtDesc(tenantId, checkKey).stream()
                    .filter(r -> r.getRunAt() != null)
                    .filter(r -> !r.getRunAt().toLocalDate().isBefore(f) && !r.getRunAt().toLocalDate().isAfter(t))
                    .sorted(Comparator.comparing(IntegrationRun::getRunAt))
                    .toList();

        long pass = runs.stream().filter(r -> "PASS".equals(r.getResult())).count();
        long fail = runs.stream().filter(r -> "FAIL".equals(r.getResult())).count();
        long err  = runs.stream().filter(r -> "ERROR".equals(r.getResult())).count();

        // Consecutive failing runs → one window, closed by the next PASS.
        List<Map<String, Object>> windows = new ArrayList<>();
        LocalDateTime openFrom = null;
        for (IntegrationRun r : runs) {
            if ("FAIL".equals(r.getResult())) {
                if (openFrom == null) openFrom = r.getRunAt();
            } else if ("PASS".equals(r.getResult()) && openFrom != null) {
                windows.add(Map.of("from", openFrom, "to", r.getRunAt(), "open", false));
                openFrom = null;
            }
        }
        if (openFrom != null) {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("from", openFrom); w.put("to", null); w.put("open", true);
            windows.add(w);
        }

        List<Map<String, Object>> rows = runs.stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("runAt", r.getRunAt());
            m.put("result", r.getResult());
            m.put("summary", r.getResultSummary());
            m.put("evidenceRecordId", r.getEvidenceRecordId());
            m.put("transition", r.getTransition());
            return m;
        }).toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checkKey", checkKey);
        out.put("from", f);
        out.put("to", t);
        out.put("period", periodView(e));
        out.put("runCount", runs.size());
        out.put("passCount", pass);
        out.put("failCount", fail);
        out.put("errorCount", err);
        out.put("currentResult", runs.isEmpty() ? null : runs.get(runs.size() - 1).getResult());
        out.put("failureWindows", windows);
        out.put("runs", rows);
        return out;
    }

    /** CSV work paper of the runs, with each run's raw payload. */
    @Transactional(readOnly = true)
    public String runHistoryCsv(Long engagementId, Long tenantId, String checkKey, LocalDate from, LocalDate to) {
        Map<String, Object> h = runHistory(engagementId, tenantId, checkKey, from, to);
        StringBuilder sb = new StringBuilder("run_id,run_at,result,summary,transition,raw_payload\r\n");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) h.get("runs");
        Map<Long, IntegrationRun> full = runRepository.findAllById(rows.stream().map(r -> (Long) r.get("id")).toList())
                .stream().collect(Collectors.toMap(IntegrationRun::getId, Function.identity()));
        for (Map<String, Object> r : rows) {
            IntegrationRun run = full.get((Long) r.get("id"));
            sb.append(r.get("id")).append(',')
              .append(r.get("runAt")).append(',')
              .append(csv(r.get("result"))).append(',')
              .append(csv(r.get("summary"))).append(',')
              .append(csv(r.get("transition"))).append(',')
              .append(csv(run == null ? null : run.getRawPayload())).append("\r\n");
        }
        return sb.toString();
    }

    public static Map<String, Object> periodView(AuditEngagement e) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", e == null || e.getAuditKind() == null ? null : e.getAuditKind().name());
        p.put("start", e == null ? null : e.getPeriodStart());
        p.put("end", e == null ? null : e.getPeriodEnd());
        return p;
    }

    private static String csv(Object v) {
        if (v == null) return "";
        String s = v.toString();
        return s.matches("(?s).*[\",\r\n].*") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }
}
