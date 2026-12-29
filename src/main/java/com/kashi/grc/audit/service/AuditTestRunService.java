package com.kashi.grc.audit.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kashi.grc.audit.domain.*;
import com.kashi.grc.audit.repository.*;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.security.PermissionGate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Round 4 — test runs, sampling, test attributes and reviewer sign-off.
 *
 * RUNS. A test with no runs behaves exactly as before. Once runs exist, the
 * test's result follows them: when every run is recorded, any FAIL fails the
 * test, all EXCEPTION is an exception, otherwise PASS — written through the
 * normal fieldwork path, so the evidence gate, the control cascade and the
 * delegation hand-offs all still apply.
 *
 * SAMPLING. The population is the list the auditor uploads. The suggested
 * sample size follows the control's frequency (the common AICPA-style guide);
 * the auditor can change it. Selection uses java.util.Random with a stored
 * seed, so it can be repeated and shown to be random.
 *
 * ATTRIBUTES. The test's steps_json, frozen on the instance, are checked on
 * every run; a ✗ on any attribute fails that run.
 *
 * SIGN-OFF. The preparer is whoever concluded (runByUserId / testedBy). A
 * reviewer — a different person holding audit:fieldwork:review — signs it off.
 * A new conclusion clears the sign-off.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuditTestRunService {

    public static final String REVIEW_PERMISSION = "audit:fieldwork:review";
    private static final int MAX_POPULATION = 20_000;

    private final AuditTestInstanceRepository    testRepo;
    private final AuditControlInstanceRepository controlRepo;
    private final AuditEngagementRepository      engagementRepo;
    private final AuditTestRunRepository         runRepo;
    private final AuditTestPopulationRepository  populationRepo;
    private final AuditTestRepository            libraryTestRepo;
    private final AuditFieldworkService          fieldworkService;
    private final PermissionGate                 permissionGate;
    private final ObjectMapper                   objectMapper;
    private final com.kashi.grc.evidence.repository.EvidenceLinkRepository evidenceLinkRepo;

    // ── Sample size guide ─────────────────────────────────────────────────────

    /** Suggested sample for a control's frequency, never more than the population. */
    public static int suggestedSampleSize(String frequency, int population) {
        int n = switch (frequency == null ? "ANNUAL" : frequency.toUpperCase(Locale.ROOT)) {
            case "ANNUAL"      -> 1;
            case "SEMI_ANNUAL" -> 2;
            case "QUARTERLY"   -> 2;
            case "MONTHLY"     -> 3;
            case "WEEKLY"      -> 10;
            case "DAILY"       -> 25;
            case "CONTINUOUS"  -> 40;   // many times a day
            default            -> 1;
        };
        return Math.max(0, Math.min(n, population));
    }

    // ── Read ──────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> view(AuditTestInstance t) {
        List<AuditTestRun> runs = runRepo.findByTestInstanceIdOrderByIdAsc(t.getId());
        AuditTestPopulation pop = populationRepo.findByTestInstanceId(t.getId()).orElse(null);
        long fails = runs.stream().filter(r -> r.getResult() == AuditTestRun.Result.FAIL).count();
        long done  = runs.stream().filter(r -> r.getResult() != null).count();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("testInstanceId", t.getId());
        out.put("frequency", t.getFrequencySnapshot());
        out.put("attributes", attributes(t));
        out.put("runCount", runs.size());
        out.put("recordedCount", done);
        out.put("failedCount", fails);
        out.put("summary", runs.isEmpty() ? null
                : fails + " of " + runs.size() + " " + (runs.get(0).getKind() == AuditTestRun.Kind.SAMPLE ? "samples" : "runs") + " failed"
                  + (done < runs.size() ? " · " + (runs.size() - done) + " still to record" : ""));
        if (pop != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("itemCount", pop.getItemCount());
            p.put("sourceNote", pop.getSourceNote());
            p.put("sampleSize", pop.getSampleSize());
            p.put("seed", pop.getSeed());
            p.put("selectedAt", pop.getSelectedAt());
            p.put("suggestedSampleSize", suggestedSampleSize(t.getFrequencySnapshot(), pop.getItemCount()));
            out.put("population", p);
        } else {
            out.put("population", null);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AuditTestRun r : runs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("kind", r.getKind().name());
            m.put("label", r.getLabel());
            m.put("populationIndex", r.getPopulationIndex());
            m.put("dueAt", r.getDueAt());
            m.put("result", r.getResult() == null ? null : r.getResult().name());
            m.put("attributeResults", readMap(r.getAttributeResultsJson()));
            m.put("notes", r.getNotes());
            m.put("performedAt", r.getPerformedAt());
            m.put("performedBy", r.getPerformedBy());
            // Evidence attached to this sample / run (entityType AUDIT_TEST_RUN).
            m.put("evidenceCount", evidenceLinkRepo.findByTargetEntityTypeAndTargetEntityIdAndTenantId(
                    "AUDIT_TEST_RUN", r.getId(), t.getTenantId()).stream()
                    .filter(l -> l.getStatus() != com.kashi.grc.evidence.domain.EvidenceLink.Status.REJECTED
                              && l.getStatus() != com.kashi.grc.evidence.domain.EvidenceLink.Status.EXPIRED).count());
            rows.add(m);
        }
        out.put("runs", rows);
        out.put("review", reviewView(t.getRunByUserId(), t.getReviewedBy(), t.getReviewedAt(), t.getReviewNotes()));
        return out;
    }

    public List<Map<String, String>> attributes(AuditTestInstance t) {
        return readList(t.getStepsSnapshot());
    }

    public List<Map<String, String>> attributesOf(String stepsJson) {
        return readList(stepsJson);
    }

    // ── Population and sample ─────────────────────────────────────────────────

    @Transactional
    public Map<String, Object> setPopulation(AuditTestInstance t, List<String> items, String sourceNote, Long userId) {
        requireOpen(t);
        List<String> clean = items == null ? List.of() : items.stream()
                .map(s -> s == null ? "" : s.trim()).filter(s -> !s.isEmpty()).toList();
        if (clean.isEmpty()) throw new BusinessException("POPULATION_EMPTY", "The population has no items. Paste one item per line.");
        if (clean.size() > MAX_POPULATION)
            throw new BusinessException("POPULATION_TOO_LARGE", "A population can have at most " + MAX_POPULATION + " items.");
        List<AuditTestRun> runs = runRepo.findByTestInstanceIdOrderByIdAsc(t.getId());
        if (runs.stream().anyMatch(r -> r.getKind() == AuditTestRun.Kind.SAMPLE && r.getResult() != null))
            throw new BusinessException("SAMPLE_IN_PROGRESS",
                    "Samples from the current population already have results. Clear them before replacing the population.");
        runs.stream().filter(r -> r.getKind() == AuditTestRun.Kind.SAMPLE).forEach(runRepo::delete);

        AuditTestPopulation p = populationRepo.findByTestInstanceId(t.getId()).orElseGet(() -> AuditTestPopulation.builder()
                .tenantId(t.getTenantId()).engagementId(t.getEngagementId()).testInstanceId(t.getId()).createdBy(userId).build());
        p.setItemsJson(write(clean));
        p.setItemCount(clean.size());
        p.setSourceNote(sourceNote == null || sourceNote.isBlank() ? null : sourceNote.trim());
        p.setSampleSize(null);
        p.setSeed(null);
        p.setSelectedAt(null);
        p.setSelectedBy(null);
        populationRepo.save(p);
        return view(t);
    }

    /** Draw the sample with a fresh seed and create one SAMPLE run per item. */
    @Transactional
    public Map<String, Object> selectSample(AuditTestInstance t, Integer size, Long userId) {
        requireOpen(t);
        AuditTestPopulation p = populationRepo.findByTestInstanceId(t.getId())
                .orElseThrow(() -> new BusinessException("NO_POPULATION", "Define the population before selecting a sample."));
        if (p.getSeed() != null)
            throw new BusinessException("SAMPLE_ALREADY_SELECTED", "The sample was already selected. Replace the population to draw again.");
        List<String> items = readStrings(p.getItemsJson());
        int n = size == null ? suggestedSampleSize(t.getFrequencySnapshot(), items.size()) : size;
        if (n < 1 || n > items.size())
            throw new BusinessException("SAMPLE_SIZE_INVALID", "Sample size must be between 1 and " + items.size() + ".");

        long seed = new java.security.SecureRandom().nextLong();
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) idx.add(i);
        Collections.shuffle(idx, new Random(seed));
        List<Integer> picked = new ArrayList<>(idx.subList(0, n));
        Collections.sort(picked);
        for (Integer i : picked) {
            runRepo.save(AuditTestRun.builder()
                    .tenantId(t.getTenantId()).engagementId(t.getEngagementId()).testInstanceId(t.getId())
                    .kind(AuditTestRun.Kind.SAMPLE).label(trim(items.get(i), 300)).populationIndex(i + 1).build());
        }
        p.setSampleSize(n);
        p.setSeed(seed);
        p.setSelectedAt(LocalDateTime.now());
        p.setSelectedBy(userId);
        populationRepo.save(p);
        log.info("[TEST-RUNS] Sample selected | test={} | population={} | n={} | seed={}", t.getId(), items.size(), n, seed);
        return view(t);
    }

    @Transactional
    public Map<String, Object> addRun(AuditTestInstance t, String kind, String label, Long userId) {
        requireOpen(t);
        AuditTestRun.Kind k = kind == null ? AuditTestRun.Kind.SINGLE : AuditTestRun.Kind.valueOf(kind.toUpperCase(Locale.ROOT));
        if (k == AuditTestRun.Kind.SAMPLE)
            throw new BusinessException("USE_SAMPLING", "Samples come from the population — use Select sample.");
        if (label == null || label.isBlank()) throw new BusinessException("LABEL_REQUIRED", "Say what this run covers, e.g. 'March 2027'.");
        runRepo.save(AuditTestRun.builder()
                .tenantId(t.getTenantId()).engagementId(t.getEngagementId()).testInstanceId(t.getId())
                .kind(k).label(trim(label.trim(), 300)).build());
        return view(t);
    }

    @Transactional
    public Map<String, Object> removeRun(AuditTestInstance t, Long runId) {
        requireOpen(t);
        AuditTestRun r = run(t, runId);
        if (r.getKind() == AuditTestRun.Kind.SAMPLE)
            throw new BusinessException("SAMPLE_FIXED", "A selected sample item cannot be removed — that would defeat the random selection.");
        runRepo.delete(r);
        return view(t);
    }

    /**
     * Record one run. Attributes not ticked fail it. When the last run is
     * recorded, the test's result is derived and written through fieldwork.
     */
    @Transactional
    public Map<String, Object> recordRun(AuditTestInstance t, Long runId, Map<String, Object> body, Long userId) {
        requireOpen(t);
        AuditTestRun r = run(t, runId);
        Map<String, Boolean> attrs = new LinkedHashMap<>();
        Object a = body.get("attributeResults");
        if (a instanceof Map<?, ?> m) m.forEach((k, v) -> attrs.put(String.valueOf(k), Boolean.TRUE.equals(v) || "true".equals(String.valueOf(v))));
        List<Map<String, String>> defined = attributes(t);
        for (Map<String, String> d : defined) attrs.putIfAbsent(d.get("key"), Boolean.FALSE);

        String raw = body.get("result") == null ? null : String.valueOf(body.get("result")).trim().toUpperCase(Locale.ROOT);
        AuditTestRun.Result res;
        if (raw == null || raw.isBlank()) {
            if (defined.isEmpty()) throw new BusinessException("RESULT_REQUIRED", "Record Pass, Fail or Exception for this run.");
            res = attrs.values().stream().allMatch(Boolean::booleanValue) ? AuditTestRun.Result.PASS : AuditTestRun.Result.FAIL;
        } else {
            try { res = AuditTestRun.Result.valueOf(raw); }
            catch (IllegalArgumentException e) { throw new BusinessException("RESULT_INVALID", "A run is Pass, Fail or Exception."); }
        }
        // A ✗ on any attribute fails the run, whatever was picked.
        if (res == AuditTestRun.Result.PASS && attrs.values().stream().anyMatch(v -> !v)) res = AuditTestRun.Result.FAIL;
        String notes = body.get("notes") == null ? null : String.valueOf(body.get("notes")).trim();
        if (res != AuditTestRun.Result.PASS && (notes == null || notes.isEmpty()))
            throw new BusinessException("NOTES_REQUIRED", "Describe what failed or why this is an exception — the report quotes it.");

        r.setResult(res);
        r.setAttributeResultsJson(attrs.isEmpty() ? null : write(attrs));
        r.setNotes(notes);
        r.setPerformedAt(LocalDateTime.now());
        r.setPerformedBy(userId);
        runRepo.save(r);

        Map<String, Object> out = view(t);
        deriveIfComplete(t, userId, out);
        return out;
    }

    /** Clear a run's result (a mistake). Leaves the test's recorded result as it is. */
    @Transactional
    public Map<String, Object> clearRun(AuditTestInstance t, Long runId) {
        requireOpen(t);
        AuditTestRun r = run(t, runId);
        r.setResult(null);
        r.setAttributeResultsJson(null);
        r.setPerformedAt(null);
        r.setPerformedBy(null);
        runRepo.save(r);
        return view(t);
    }

    private void deriveIfComplete(AuditTestInstance t, Long userId, Map<String, Object> out) {
        List<AuditTestRun> runs = runRepo.findByTestInstanceIdOrderByIdAsc(t.getId());
        if (runs.isEmpty() || runs.stream().anyMatch(r -> r.getResult() == null)) return;
        long fails = runs.stream().filter(r -> r.getResult() == AuditTestRun.Result.FAIL).count();
        boolean allException = runs.stream().allMatch(r -> r.getResult() == AuditTestRun.Result.EXCEPTION);
        String derived = fails > 0 ? "FAIL" : allException ? "EXCEPTION" : "PASS";
        String word = runs.get(0).getKind() == AuditTestRun.Kind.SAMPLE ? "samples" : "runs";
        Map<String, String> fields = new HashMap<>();
        fields.put("testResult", derived);
        if (fails > 0) fields.put("failureDetail", fails + " of " + runs.size() + " " + word + " failed. "
                + String.join("; ", runs.stream().filter(r -> r.getResult() == AuditTestRun.Result.FAIL)
                        .map(r -> r.getLabel() + (r.getNotes() == null ? "" : ": " + r.getNotes())).limit(20).toList()));
        if (allException) fields.put("exceptionReason", "Every " + word.substring(0, word.length() - 1) + " was recorded as an exception.");
        try {
            fieldworkService.recordTestResult(t, fields, userId, t.getTenantId());
            out.put("derivedResult", derived);
        } catch (BusinessException e) {
            // e.g. EVIDENCE_REQUIRED for a PASS with no work paper: the runs are
            // saved; the auditor concludes once evidence is attached.
            out.put("derivedResult", derived);
            out.put("derivationBlocked", e.getMessage());
        }
    }

    // ── Attributes on the library test ───────────────────────────────────────

    @Transactional
    public List<Map<String, String>> setLibraryAttributes(AuditTest test, List<Map<String, Object>> steps) {
        List<Map<String, String>> clean = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        if (steps != null) for (Map<String, Object> s : steps) {
            String label = s.get("label") == null ? "" : String.valueOf(s.get("label")).trim();
            if (label.isEmpty()) continue;
            String key = s.get("key") == null || String.valueOf(s.get("key")).isBlank()
                    ? label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_|_$", "")
                    : String.valueOf(s.get("key")).trim();
            if (key.length() > 60) key = key.substring(0, 60);
            String base = key; int i = 2;
            while (!keys.add(key)) key = base + "_" + i++;
            clean.add(Map.of("key", key, "label", trim(label, 200)));
        }
        if (clean.size() > 20) throw new BusinessException("TOO_MANY_ATTRIBUTES", "A test can have at most 20 attributes.");
        test.setStepsJson(clean.isEmpty() ? null : write(clean));
        libraryTestRepo.save(test);
        return clean;
    }

    // ── Reviewer sign-off ─────────────────────────────────────────────────────

    @Transactional
    public Map<String, Object> signOffTest(AuditTestInstance t, String notes, Long userId) {
        permissionGate.require(REVIEW_PERMISSION);
        if (t.getTestResult() == null || t.getTestResult() == AuditTestInstance.TestResult.NOT_RUN)
            throw new BusinessException("NOT_CONCLUDED", "The test has no result to review yet.");
        if (Objects.equals(t.getRunByUserId(), userId))
            throw new BusinessException("SELF_REVIEW", "You concluded this test — a different person has to review it.", HttpStatus.FORBIDDEN);
        t.setReviewedBy(userId);
        t.setReviewedAt(LocalDateTime.now());
        t.setReviewNotes(notes == null || notes.isBlank() ? null : notes.trim());
        testRepo.save(t);
        return reviewView(t.getRunByUserId(), t.getReviewedBy(), t.getReviewedAt(), t.getReviewNotes());
    }

    @Transactional
    public Map<String, Object> signOffControl(AuditControlInstance c, String notes, Long userId) {
        permissionGate.require(REVIEW_PERMISSION);
        if (c.getTestResult() == null || c.getTestResult() == AuditControlInstance.TestResult.NOT_TESTED)
            throw new BusinessException("NOT_CONCLUDED", "The control has no conclusion to review yet.");
        if (Objects.equals(c.getTestedBy(), userId))
            throw new BusinessException("SELF_REVIEW", "You concluded this control — a different person has to review it.", HttpStatus.FORBIDDEN);
        c.setReviewedBy(userId);
        c.setReviewedAt(LocalDateTime.now());
        c.setReviewNotes(notes == null || notes.isBlank() ? null : notes.trim());
        controlRepo.save(c);
        return reviewView(c.getTestedBy(), c.getReviewedBy(), c.getReviewedAt(), c.getReviewNotes());
    }

    /** Concluded controls and tests in the engagement still without a reviewer's sign-off. */
    @Transactional(readOnly = true)
    public Map<String, Object> pendingReview(Long engagementId) {
        long controls = controlRepo.findByEngagementId(engagementId).stream()
                .filter(c -> c.getTestResult() != null && c.getTestResult() != AuditControlInstance.TestResult.NOT_TESTED)
                .filter(c -> c.getReviewedBy() == null).count();
        long tests = testRepo.findByEngagementIdOrderByTestNameSnapshotAsc(engagementId).stream()
                .filter(t -> t.getTestResult() != null && t.getTestResult() != AuditTestInstance.TestResult.NOT_RUN)
                .filter(t -> t.getReviewedBy() == null).count();
        return Map.of("controls", controls, "tests", tests);
    }

    public static Map<String, Object> reviewView(Long preparedBy, Long reviewedBy, LocalDateTime at, String notes) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("preparedBy", preparedBy);
        m.put("reviewedBy", reviewedBy);
        m.put("reviewedAt", at);
        m.put("reviewNotes", notes);
        return m;
    }

    // ── Rolling engagements: periodic runs ───────────────────────────────────

    /**
     * For ROLLING engagements: one PERIODIC run per manual test per period of
     * its frequency, labelled by the period ("2027-03", "2027-Q1"). Automated
     * tests are left to their integration. Idempotent per label.
     */
    @Transactional
    public int schedulePeriodicRuns(AuditEngagement e, LocalDate today) {
        if (e.getAuditKind() != AuditEngagement.AuditKind.ROLLING) return 0;
        if (e.getPeriodStart() != null && today.isBefore(e.getPeriodStart())) return 0;
        if (e.getPeriodEnd() != null && today.isAfter(e.getPeriodEnd())) return 0;
        int created = 0;
        for (AuditTestInstance t : testRepo.findByEngagementIdOrderByTestNameSnapshotAsc(e.getId())) {
            if (t.getAutomationKeySnapshot() != null && !t.getAutomationKeySnapshot().isBlank()) continue;
            String label = periodLabel(t.getFrequencySnapshot(), today);
            if (label == null || runRepo.existsByTestInstanceIdAndKindAndLabel(t.getId(), AuditTestRun.Kind.PERIODIC, label)) continue;
            runRepo.save(AuditTestRun.builder()
                    .tenantId(t.getTenantId()).engagementId(e.getId()).testInstanceId(t.getId())
                    .kind(AuditTestRun.Kind.PERIODIC).label(label).dueAt(periodEnd(t.getFrequencySnapshot(), today)).build());
            created++;
        }
        return created;
    }

    static String periodLabel(String frequency, LocalDate d) {
        String f = frequency == null ? "ANNUAL" : frequency.toUpperCase(Locale.ROOT);
        return switch (f) {
            case "DAILY"       -> d.toString();
            case "WEEKLY"      -> d.getYear() + "-W" + String.format("%02d", d.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR));
            case "MONTHLY"     -> String.format("%d-%02d", d.getYear(), d.getMonthValue());
            case "QUARTERLY"   -> d.getYear() + "-Q" + ((d.getMonthValue() - 1) / 3 + 1);
            case "SEMI_ANNUAL" -> d.getYear() + "-H" + (d.getMonthValue() <= 6 ? 1 : 2);
            case "ANNUAL"      -> String.valueOf(d.getYear());
            default            -> null;   // CONTINUOUS: automated only
        };
    }

    static LocalDateTime periodEnd(String frequency, LocalDate d) {
        String f = frequency == null ? "ANNUAL" : frequency.toUpperCase(Locale.ROOT);
        LocalDate end = switch (f) {
            case "DAILY"       -> d;
            case "WEEKLY"      -> d.with(java.time.DayOfWeek.SUNDAY);
            case "MONTHLY"     -> d.withDayOfMonth(d.lengthOfMonth());
            case "QUARTERLY"   -> d.withMonth(((d.getMonthValue() - 1) / 3) * 3 + 3).withDayOfMonth(1).plusMonths(1).minusDays(1);
            case "SEMI_ANNUAL" -> d.getMonthValue() <= 6 ? LocalDate.of(d.getYear(), 6, 30) : LocalDate.of(d.getYear(), 12, 31);
            default            -> LocalDate.of(d.getYear(), 12, 31);
        };
        return end.atTime(23, 59);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void requireOpen(AuditTestInstance t) {
        AuditEngagement e = engagementRepo.findById(t.getEngagementId())
                .orElseThrow(() -> new ResourceNotFoundException("AuditEngagement", t.getEngagementId()));
        if (e.getStatus() == AuditEngagement.Status.FINAL_REPORT || e.getStatus() == AuditEngagement.Status.CLOSED
                || e.getStatus() == AuditEngagement.Status.CANCELLED)
            throw new BusinessException("ENGAGEMENT_LOCKED", "Fieldwork is closed for this engagement.");
    }

    private AuditTestRun run(AuditTestInstance t, Long runId) {
        AuditTestRun r = runRepo.findById(runId).orElseThrow(() -> new ResourceNotFoundException("AuditTestRun", runId));
        if (!r.getTestInstanceId().equals(t.getId())) throw new ResourceNotFoundException("AuditTestRun", runId);
        return r;
    }

    private static String trim(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }

    private String write(Object o) {
        try { return objectMapper.writeValueAsString(o); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private List<Map<String, String>> readList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try { return objectMapper.readValue(json, new TypeReference<List<Map<String, String>>>() {}); }
        catch (Exception e) { return List.of(); }
    }

    private List<String> readStrings(String json) {
        try { return objectMapper.readValue(json, new TypeReference<List<String>>() {}); }
        catch (Exception e) { return List.of(); }
    }

    private Map<String, Boolean> readMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try { return objectMapper.readValue(json, new TypeReference<Map<String, Boolean>>() {}); }
        catch (Exception e) { return Map.of(); }
    }
}
