package com.kashi.grc.assessment.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kashi.grc.ai.chat.AiChatService;
import com.kashi.grc.ai.domain.AiEnums.TaskType;
import com.kashi.grc.ai.guardrail.PromptInjectionScanner;
import com.kashi.grc.assessment.domain.*;
import com.kashi.grc.assessment.repository.*;
import com.kashi.grc.common.config.multitenancy.TenantContext;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.document.domain.Document;
import com.kashi.grc.document.domain.DocumentLink;
import com.kashi.grc.document.repository.DocumentLinkRepository;
import com.kashi.grc.document.repository.DocumentRepository;
import com.kashi.grc.notification.service.NotificationService;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.vendor.repository.VendorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * AI review of a vendor's answers — a second pair of eyes for the reviewers.
 *
 * ── WHAT IT PRODUCES ──────────────────────────────────────────────────────
 *   per answer   a suggested verdict (PASS / PARTIAL / FAIL) with a one-line
 *                reason, and an evidence flag: OK, MISSING, WEAK, UNRELATED,
 *                NOT_READ (an image or scan it could not read) or NOT_NEEDED
 *   overall      a short summary, strengths, gaps and suggested findings for
 *                the review lead
 *
 * ── WHAT IT NEVER DOES ────────────────────────────────────────────────────
 * Save a verdict, raise a finding or touch a score. A reviewer takes a
 * suggestion with one click, which goes through the normal reviewer-eval
 * endpoint with its own access check — so an AI suggestion can only become a
 * verdict through someone allowed to give one.
 *
 * ── HOW IT RUNS ───────────────────────────────────────────────────────────
 * In the background: one model call per section (questions in groups of 12),
 * then one for the summary. Each section's answers, the chosen option and its
 * score, and short excerpts of the attached evidence (EvidenceTextReader) are
 * sent; vendor text is passed through the prompt-injection scanner and marked
 * as untrusted. A section that fails is skipped and the rest carry on. The
 * person who started it is notified when it is done.
 *
 * ── WHO MAY RUN IT ────────────────────────────────────────────────────────
 * The organisation's reviewers: whoever holds the review step's task, or has
 * questions delegated to them for review. Anyone in the organisation who can
 * open the assessment may read the result. Vendor users can do neither.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssessmentAiReviewService {

    static final String SUGGEST_PROMPT = "assessment.review.suggest";
    static final String SUMMARY_PROMPT = "assessment.review.summary";
    private static final int CHUNK = 12;
    private static final int EXCERPT_CHARS = 1500;
    private static final int MAX_FILES_PER_QUESTION = 3;
    private static final Set<String> VERDICTS = Set.of("PASS", "PARTIAL", "FAIL");
    private static final Set<String> EVIDENCE = Set.of("OK", "MISSING", "WEAK", "UNRELATED", "NOT_READ", "NOT_NEEDED");

    private final VendorAssessmentRepository            assessmentRepository;
    private final AssessmentQuestionInstanceRepository  questionRepository;
    private final AssessmentResponseRepository          responseRepository;
    private final AssessmentOptionInstanceRepository    optionRepository;
    private final AssessmentSectionInstanceRepository   sectionRepository;
    private final AssessmentAiReviewRepository          reviewRepository;
    private final AssessmentAiSuggestionRepository      suggestionRepository;
    private final DocumentLinkRepository                linkRepository;
    private final DocumentRepository                    documentRepository;
    private final VendorRepository                      vendorRepository;
    private final EvidenceTextReader                    evidenceReader;
    private final AiChatService                         chatService;
    private final PromptInjectionScanner                injectionScanner;
    private final AssessmentAccessGuard                 accessGuard;
    private final NotificationService                   notificationService;
    private final UtilityService                        utilityService;
    private final ObjectMapper                          mapper;
    private final PlatformTransactionManager            txManager;

    // ══════════════════════ read ═══════════════════════════════════════════

    @Transactional(readOnly = true)
    public Map<String, Object> get(Long assessmentId) {
        User me = utilityService.getLoggedInDataContext();
        VendorAssessment a = assessmentInTenant(assessmentId, me);
        refuseVendorSide(me);
        accessGuard.assertCanRead(a, me.getId(), "view the AI review");

        Optional<AssessmentAiReview> review = reviewRepository.findFirstByTenantIdAndAssessmentIdOrderByIdDesc(a.getTenantId(), a.getId());
        Map<Long, LocalDateTime> answeredAt = new HashMap<>();
        for (AssessmentResponse r : latestResponses(a.getId()).values()) answeredAt.put(r.getQuestionInstanceId(), r.getSubmittedAt());

        Map<String, Object> suggestions = new LinkedHashMap<>();
        for (AssessmentAiSuggestion s : suggestionRepository.findByTenantIdAndAssessmentId(a.getTenantId(), a.getId())) {
            LocalDateTime now = answeredAt.get(s.getQuestionInstanceId());
            boolean stale = now != null && (s.getAnswerSubmittedAt() == null || now.isAfter(s.getAnswerSubmittedAt()));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("verdict", s.getVerdict());
            m.put("reason", s.getReason());
            m.put("evidenceFlag", s.getEvidenceFlag());
            m.put("evidenceNote", s.getEvidenceNote());
            m.put("stale", stale);
            suggestions.put(String.valueOf(s.getQuestionInstanceId()), m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("review", review.map(this::view).orElse(null));
        out.put("suggestions", suggestions);
        out.put("canRun", canRun(a, me));
        return out;
    }

    // ══════════════════════ start ══════════════════════════════════════════

    public Map<String, Object> start(Long assessmentId) {
        User me = utilityService.getLoggedInDataContext();
        VendorAssessment a = assessmentInTenant(assessmentId, me);
        refuseVendorSide(me);
        if (!canRun(a, me)) {
            throw new BusinessException("ACCESS_DENIED",
                    "Only this assessment's reviewers can run the AI review.", HttpStatus.FORBIDDEN);
        }
        Optional<AssessmentAiReview> last = reviewRepository.findFirstByTenantIdAndAssessmentIdOrderByIdDesc(a.getTenantId(), a.getId());
        if (last.isPresent() && "RUNNING".equals(last.get().getStatus())
                && last.get().getStartedAt() != null && last.get().getStartedAt().isAfter(LocalDateTime.now().minusMinutes(15))) {
            return view(last.get());                       // already running — don't start a second one
        }
        long answered = latestResponses(a.getId()).values().stream().filter(this::hasAnswer).count();
        if (answered == 0) {
            throw new BusinessException("NOTHING_TO_REVIEW", "There are no answers to review yet.");
        }

        AssessmentAiReview review = reviewRepository.save(AssessmentAiReview.builder()
                .tenantId(a.getTenantId())
                .assessmentId(a.getId())
                .status("RUNNING")
                .questionsTotal(questionRepository.findByAssessmentIdOrderByOrderNo(a.getId()).size())
                .questionsReviewed(0)
                .startedBy(me.getId())
                .startedAt(LocalDateTime.now())
                .build());

        SecurityContext security = SecurityContextHolder.getContext();
        Long tenantCtx = TenantContext.getCurrentTenant();
        Long reviewId = review.getId(), tenantId = a.getTenantId(), userId = me.getId();
        Thread t = new Thread(() -> {
            SecurityContextHolder.setContext(security);
            if (tenantCtx != null) TenantContext.setCurrentTenant(tenantCtx);
            try {
                run(reviewId, assessmentId, tenantId, userId);
            } finally {
                SecurityContextHolder.clearContext();
                TenantContext.clear();
                UtilityService.clearRequestCache();
            }
        }, "assessment-ai-review-" + assessmentId);
        t.setDaemon(true);
        t.start();
        log.info("[AI-REVIEW] started | assessmentId={} | reviewId={} | by={}", assessmentId, reviewId, userId);
        return view(review);
    }

    // ══════════════════════ the run ════════════════════════════════════════

    private void run(Long reviewId, Long assessmentId, Long tenantId, Long userId) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        String vendorName = "the vendor";
        try {
            VendorAssessment a = assessmentRepository.findById(assessmentId).orElseThrow();
            vendorName = vendorRepository.findById(a.getVendorId()).map(v -> v.getName()).orElse(vendorName);

            List<AssessmentQuestionInstance> questions = questionRepository.findByAssessmentIdOrderByOrderNo(assessmentId);
            Map<Long, AssessmentResponse> responses = latestResponses(assessmentId);
            List<Long> qIds = questions.stream().map(AssessmentQuestionInstance::getId).toList();
            Map<Long, List<AssessmentOptionInstance>> options = optionRepository.findByQuestionInstanceIdInOrderByOrderNo(qIds)
                    .stream().collect(Collectors.groupingBy(AssessmentOptionInstance::getQuestionInstanceId));
            Map<Long, String> sectionNames = new HashMap<>();
            sectionRepository.findAllById(questions.stream().map(AssessmentQuestionInstance::getSectionInstanceId)
                            .filter(Objects::nonNull).distinct().toList())
                    .forEach(s -> sectionNames.put(s.getId(), s.getSectionNameSnapshot()));
            Map<Long, List<Document>> evidence = evidenceByQuestion(qIds);

            // Section by section, in groups of CHUNK.
            Map<Long, List<AssessmentQuestionInstance>> bySection = new LinkedHashMap<>();
            for (AssessmentQuestionInstance q : questions) bySection.computeIfAbsent(q.getSectionInstanceId(), k -> new ArrayList<>()).add(q);

            int reviewed = 0, failedChunks = 0, chunks = 0;
            for (Map.Entry<Long, List<AssessmentQuestionInstance>> e : bySection.entrySet()) {
                String section = Optional.ofNullable(sectionNames.get(e.getKey())).orElse("Questions");
                List<AssessmentQuestionInstance> qs = e.getValue();
                for (int i = 0; i < qs.size(); i += CHUNK) {
                    List<AssessmentQuestionInstance> part = qs.subList(i, Math.min(qs.size(), i + CHUNK));
                    chunks++;
                    try {
                        int n = reviewChunk(tx, reviewId, a, vendorName, section, part, responses, options, evidence, userId);
                        reviewed += n;
                        final int done = reviewed;
                        tx.executeWithoutResult(s -> reviewRepository.findById(reviewId).ifPresent(r -> {
                            r.setQuestionsReviewed(done);
                            reviewRepository.save(r);
                        }));
                    } catch (Exception ex) {
                        failedChunks++;
                        log.warn("[AI-REVIEW] section '{}' failed | assessmentId={} | {}", section, assessmentId, ex.getMessage());
                    }
                }
            }
            if (chunks > 0 && failedChunks == chunks) throw new IllegalStateException("the AI service did not answer");

            Map<String, Object> sum = summarise(a, vendorName, questions, sectionNames, userId);
            final int total = reviewed;
            final String note = failedChunks > 0 ? failedChunks + " of " + chunks + " groups could not be reviewed" : null;
            tx.executeWithoutResult(s -> reviewRepository.findById(reviewId).ifPresent(r -> {
                r.setStatus("DONE");
                r.setQuestionsReviewed(total);
                r.setSummary((String) sum.get("summary"));
                r.setStrengthsJson(json(sum.get("strengths")));
                r.setGapsJson(json(sum.get("gaps")));
                r.setFindingsJson(json(sum.get("suggestedFindings")));
                r.setError(note);
                r.setFinishedAt(LocalDateTime.now());
                reviewRepository.save(r);
            }));
            notificationService.send(userId, "AI_REVIEW_READY",
                    "AI review of " + vendorName + "'s answers is ready — " + total + " answers checked.",
                    "ASSESSMENT", assessmentId);
            log.info("[AI-REVIEW] done | assessmentId={} | reviewed={} | failedGroups={}", assessmentId, total, failedChunks);
        } catch (Exception e) {
            log.error("[AI-REVIEW] failed | assessmentId={} | {}", assessmentId, e.getMessage());
            String msg = e.getMessage() == null ? "unexpected error" : e.getMessage();
            try {
                tx.executeWithoutResult(s -> reviewRepository.findById(reviewId).ifPresent(r -> {
                    r.setStatus("FAILED");
                    r.setError(msg.length() > 900 ? msg.substring(0, 900) : msg);
                    r.setFinishedAt(LocalDateTime.now());
                    reviewRepository.save(r);
                }));
                notificationService.send(userId, "AI_REVIEW_FAILED",
                        "AI review of " + vendorName + "'s answers couldn't finish: " + msg, "ASSESSMENT", assessmentId);
            } catch (Exception ignored) { /* nothing more to do */ }
        }
    }

    private int reviewChunk(TransactionTemplate tx, Long reviewId, VendorAssessment a, String vendorName, String section,
                            List<AssessmentQuestionInstance> part, Map<Long, AssessmentResponse> responses,
                            Map<Long, List<AssessmentOptionInstance>> options, Map<Long, List<Document>> evidence,
                            Long userId) {
        StringBuilder sb = new StringBuilder();
        for (AssessmentQuestionInstance q : part) {
            AssessmentResponse r = responses.get(q.getId());
            sb.append("[questionId ").append(q.getId()).append("] ").append(nz(q.getQuestionTextSnapshot())).append('\n');
            sb.append("  type: ").append(nz(q.getResponseType()))
              .append(q.isMandatory() ? " · mandatory" : "")
              .append(q.isRequiresEvidence() ? " · evidence required" : "").append('\n');
            sb.append("  answer: ").append(answerText(q, r, options.getOrDefault(q.getId(), List.of()))).append('\n');
            List<Document> files = evidence.getOrDefault(q.getId(), List.of());
            if (files.isEmpty()) sb.append("  evidence: none attached\n");
            else {
                sb.append("  evidence:\n");
                int k = 0;
                for (Document d : files) {
                    if (k++ >= MAX_FILES_PER_QUESTION) { sb.append("    (+").append(files.size() - MAX_FILES_PER_QUESTION).append(" more files)\n"); break; }
                    EvidenceTextReader.Excerpt ex = evidenceReader.read(d, EXCERPT_CHARS);
                    sb.append("    - ").append(nz(d.getFileName()));
                    if (ex.read()) sb.append(": \"").append(ex.text().replace("\n", " ")).append("\"\n");
                    else sb.append(" (").append(ex.note()).append(")\n");
                }
            }
        }
        String block = injectionScanner.wrapUntrusted("vendor-answers", injectionScanner.scan(sb.toString()).sanitised());

        AiChatService.AiResult res = chatService.completeJson(
                AiChatService.AiCall.of(SUGGEST_PROMPT, TaskType.ASSESSMENT_ANSWER_SUGGEST)
                        .tenant(a.getTenantId()).user(userId)
                        .entity("ASSESSMENT", a.getId())
                        .pipeline("assessment.ai-review")
                        .var("vendorName", vendorName)
                        .var("sectionName", section)
                        .var("questions", block));
        JsonNode items = res.json() == null ? null : res.json().path("items");
        if (items == null || !items.isArray()) throw new IllegalStateException("no items in the AI answer");

        Map<Long, AssessmentQuestionInstance> inPart = part.stream().collect(Collectors.toMap(AssessmentQuestionInstance::getId, q -> q));
        List<AssessmentAiSuggestion> rows = new ArrayList<>();
        for (JsonNode it : items) {
            long qid = it.path("questionId").asLong(-1);
            if (!inPart.containsKey(qid)) continue;                                   // only the questions we sent
            String verdict = it.path("verdict").asText("").toUpperCase(Locale.ROOT);
            if (!VERDICTS.contains(verdict)) continue;
            String flag = it.path("evidence").asText("").toUpperCase(Locale.ROOT);
            AssessmentResponse r = responses.get(qid);
            rows.add(AssessmentAiSuggestion.builder()
                    .tenantId(a.getTenantId())
                    .assessmentId(a.getId())
                    .questionInstanceId(qid)
                    .verdict(verdict)
                    .reason(cut(it.path("reason").asText(""), 600))
                    .evidenceFlag(EVIDENCE.contains(flag) ? flag : null)
                    .evidenceNote(cut(it.path("evidenceNote").asText(""), 400))
                    .answerSubmittedAt(r != null ? r.getSubmittedAt() : null)
                    .reviewId(reviewId)
                    .interactionId(res.interactionId())
                    .build());
        }
        tx.executeWithoutResult(s -> {
            Set<Long> ids = rows.stream().map(AssessmentAiSuggestion::getQuestionInstanceId).collect(Collectors.toSet());
            List<AssessmentAiSuggestion> old = suggestionRepository.findByTenantIdAndAssessmentId(a.getTenantId(), a.getId())
                    .stream().filter(o -> ids.contains(o.getQuestionInstanceId())).toList();
            suggestionRepository.deleteAll(old);
            suggestionRepository.flush();
            suggestionRepository.saveAll(rows);
        });
        return rows.size();
    }

    private Map<String, Object> summarise(VendorAssessment a, String vendorName, List<AssessmentQuestionInstance> questions,
                                          Map<Long, String> sectionNames, Long userId) {
        Map<Long, AssessmentAiSuggestion> sug = suggestionRepository.findByTenantIdAndAssessmentId(a.getTenantId(), a.getId())
                .stream().collect(Collectors.toMap(AssessmentAiSuggestion::getQuestionInstanceId, s -> s, (x, y) -> y));
        if (sug.isEmpty()) return Map.of("summary", "No answers could be reviewed.");
        Map<String, Long> counts = sug.values().stream().collect(Collectors.groupingBy(AssessmentAiSuggestion::getVerdict, Collectors.counting()));
        StringBuilder d = new StringBuilder();
        for (AssessmentQuestionInstance q : questions) {
            AssessmentAiSuggestion s = sug.get(q.getId());
            if (s == null) continue;
            d.append("[").append(q.getId()).append("] ")
             .append(Optional.ofNullable(sectionNames.get(q.getSectionInstanceId())).orElse("")).append(" — ")
             .append(cut(nz(q.getQuestionTextSnapshot()), 200)).append(" → ").append(s.getVerdict())
             .append(": ").append(nz(s.getReason()));
            if (s.getEvidenceFlag() != null && !"NOT_NEEDED".equals(s.getEvidenceFlag())) {
                d.append(" (evidence ").append(s.getEvidenceFlag().toLowerCase()).append(")");
            }
            d.append('\n');
        }
        String totals = "PASS " + counts.getOrDefault("PASS", 0L) + ", PARTIAL " + counts.getOrDefault("PARTIAL", 0L)
                + ", FAIL " + counts.getOrDefault("FAIL", 0L) + " of " + questions.size() + " questions";
        try {
            AiChatService.AiResult res = chatService.completeJson(
                    AiChatService.AiCall.of(SUMMARY_PROMPT, TaskType.VENDOR_REPORT_SUMMARY)
                            .tenant(a.getTenantId()).user(userId)
                            .entity("ASSESSMENT", a.getId())
                            .pipeline("assessment.ai-review")
                            .var("vendorName", vendorName)
                            .var("totals", totals)
                            .var("digest", injectionScanner.wrapUntrusted("answer-digest", injectionScanner.scan(d.toString()).sanitised())));
            JsonNode j = res.json();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("summary", j == null ? null : cut(j.path("summary").asText(""), 2000));
            m.put("strengths", j == null ? List.of() : mapper.convertValue(j.path("strengths"), new TypeReference<List<String>>() {}));
            m.put("gaps", j == null ? List.of() : mapper.convertValue(j.path("gaps"), new TypeReference<List<String>>() {}));
            m.put("suggestedFindings", j == null ? List.of() : mapper.convertValue(j.path("suggestedFindings"), new TypeReference<List<Map<String, Object>>>() {}));
            return m;
        } catch (Exception e) {
            log.warn("[AI-REVIEW] summary failed | assessmentId={} | {}", a.getId(), e.getMessage());
            return Map.of("summary", "Suggestions are ready; the summary could not be written (" + totals + ").");
        }
    }

    // ══════════════════════ helpers ════════════════════════════════════════

    /** Reviewers only: the step's task holder, or someone with questions delegated for review. */
    private boolean canRun(VendorAssessment a, User me) {
        if (me.getVendorId() != null) return false;
        try {
            accessGuard.assertHasLiveTask(a, me.getId(), "run the AI review");
            return true;
        } catch (BusinessException denied) {
            return questionRepository.findByAssessmentIdOrderByOrderNo(a.getId()).stream()
                    .anyMatch(q -> me.getId().equals(q.getReviewerAssignedUserId()));
        }
    }

    private VendorAssessment assessmentInTenant(Long assessmentId, User me) {
        return assessmentRepository.findById(assessmentId)
                .filter(a -> Objects.equals(a.getTenantId(), me.getTenantId()))
                .orElseThrow(() -> new ResourceNotFoundException("Assessment", assessmentId));
    }

    private static void refuseVendorSide(User me) {
        if (me.getVendorId() != null) {
            throw new BusinessException("ACCESS_DENIED", "The AI review is for the organisation's reviewers.", HttpStatus.FORBIDDEN);
        }
    }

    /** The latest response per question (responses are append-only per question; highest id wins). */
    private Map<Long, AssessmentResponse> latestResponses(Long assessmentId) {
        Map<Long, AssessmentResponse> out = new HashMap<>();
        for (AssessmentResponse r : responseRepository.findByAssessmentId(assessmentId)) {
            if (r.getQuestionInstanceId() == null) continue;
            AssessmentResponse cur = out.get(r.getQuestionInstanceId());
            if (cur == null || (r.getId() != null && cur.getId() != null && r.getId() > cur.getId())) out.put(r.getQuestionInstanceId(), r);
        }
        return out;
    }

    private boolean hasAnswer(AssessmentResponse r) {
        return r != null && (r.getSelectedOptionInstanceId() != null || (r.getResponseText() != null && !r.getResponseText().isBlank()));
    }

    private Map<Long, List<Document>> evidenceByQuestion(List<Long> qIds) {
        if (qIds.isEmpty()) return Map.of();
        List<DocumentLink> links = linkRepository.findByEntityTypeAndEntityIdIn("QUESTION_RESPONSE", qIds);
        Map<Long, Document> docs = documentRepository.findAllById(links.stream().map(DocumentLink::getDocumentId).distinct().toList())
                .stream().filter(d -> "ACTIVE".equals(d.getStatus()))
                .collect(Collectors.toMap(Document::getId, d -> d));
        Map<Long, List<Document>> out = new HashMap<>();
        for (DocumentLink l : links) {
            Document d = docs.get(l.getDocumentId());
            if (d != null) out.computeIfAbsent(l.getEntityId(), k -> new ArrayList<>()).add(d);
        }
        return out;
    }

    /** The answer in words: chosen option(s) with their score, plus any text. */
    private String answerText(AssessmentQuestionInstance q, AssessmentResponse r, List<AssessmentOptionInstance> opts) {
        if (!hasAnswer(r)) return "(no answer)";
        double max = opts.stream().map(AssessmentOptionInstance::getScore).filter(Objects::nonNull).mapToDouble(Double::doubleValue).max().orElse(0);
        Map<Long, AssessmentOptionInstance> byId = opts.stream().collect(Collectors.toMap(AssessmentOptionInstance::getId, o -> o, (x, y) -> x));
        List<Long> chosen = new ArrayList<>();
        if (r.getSelectedOptionInstanceId() != null) chosen.add(r.getSelectedOptionInstanceId());
        String text = r.getResponseText();
        if (text != null && text.trim().startsWith("[")) {
            try {
                chosen.addAll(Arrays.asList(mapper.readValue(text.trim(), Long[].class)));
                text = null;                                    // the ids, not prose
            } catch (Exception ignored) { /* real text that starts with '[' */ }
        }
        StringBuilder sb = new StringBuilder();
        for (Long id : new LinkedHashSet<>(chosen)) {
            AssessmentOptionInstance o = byId.get(id);
            if (o == null) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append('"').append(nz(o.getOptionValue())).append('"');
            if (o.getScore() != null && max > 0) sb.append(" (score ").append(fmt(o.getScore())).append(" of ").append(fmt(max)).append(")");
        }
        if (text != null && !text.isBlank()) {
            if (sb.length() > 0) sb.append(" — ");
            sb.append(cut(text.trim(), 1500));
        }
        return sb.length() == 0 ? "(no answer)" : sb.toString();
    }

    private Map<String, Object> view(AssessmentAiReview r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reviewId", r.getId());
        m.put("status", r.getStatus());
        m.put("questionsTotal", r.getQuestionsTotal());
        m.put("questionsReviewed", r.getQuestionsReviewed());
        m.put("summary", r.getSummary());
        m.put("strengths", parse(r.getStrengthsJson()));
        m.put("gaps", parse(r.getGapsJson()));
        m.put("suggestedFindings", parse(r.getFindingsJson()));
        m.put("note", r.getError());
        m.put("startedAt", r.getStartedAt());
        m.put("finishedAt", r.getFinishedAt());
        return m;
    }

    private Object parse(String json) {
        if (json == null || json.isBlank()) return List.of();
        try { return mapper.readValue(json, Object.class); } catch (Exception e) { return List.of(); }
    }

    private String json(Object o) {
        if (o == null) return null;
        try { return mapper.writeValueAsString(o); } catch (Exception e) { return null; }
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static String cut(String s, int max) {
        if (s == null) return null;
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }

    private static String fmt(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }
}
