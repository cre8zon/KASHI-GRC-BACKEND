package com.kashi.grc.assessment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kashi.grc.assessment.domain.AssessmentOptionInstance;
import com.kashi.grc.assessment.domain.AssessmentQuestionInstance;
import com.kashi.grc.assessment.domain.AssessmentResponse;
import com.kashi.grc.assessment.domain.VendorAssessment;
import com.kashi.grc.assessment.repository.AssessmentOptionInstanceRepository;
import com.kashi.grc.assessment.repository.AssessmentQuestionInstanceRepository;
import com.kashi.grc.assessment.repository.AssessmentResponseRepository;
import com.kashi.grc.assessment.repository.VendorAssessmentRepository;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.util.UtilityService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Re-assessment: the vendor's answers from its last completed assessment,
 * lined up against the questions of the current one.
 *
 * Read-only on purpose. Nothing is copied into the new assessment here: the
 * vendor's screen offers "Use last answer" (per question, or for all of the
 * caller's unanswered questions), and that goes through the ordinary answer
 * endpoint — the same access checks, section locks, scoring and KashiGuard
 * rules as typing the answer. Evidence is never carried over: last year's
 * report is not this year's evidence.
 *
 * Matching: the library question both came from (original_question_id);
 * failing that, the same question text. A choice answer is carried only when
 * every chosen option still exists in the new question (by its text) — a
 * reworded option list is not guessed at.
 */
@Service
@RequiredArgsConstructor
public class AssessmentPreviousAnswerService {

    private final VendorAssessmentRepository           assessmentRepository;
    private final AssessmentQuestionInstanceRepository questionRepository;
    private final AssessmentOptionInstanceRepository   optionRepository;
    private final AssessmentResponseRepository         responseRepository;
    private final AssessmentAccessGuard                accessGuard;
    private final UtilityService                       utilityService;
    private final ObjectMapper                         mapper;

    @Transactional(readOnly = true)
    public Map<String, Object> previousAnswers(Long assessmentId) {
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        Long userId = utilityService.getLoggedInDataContext().getId();
        VendorAssessment current = assessmentRepository.findByIdAndTenantId(assessmentId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("VendorAssessment", assessmentId));
        accessGuard.assertCanRead(current, userId, "see previous answers");

        // The most recent COMPLETED assessment of the same vendor, other than this one.
        VendorAssessment previous = assessmentRepository.findByVendorId(current.getVendorId()).stream()
                .filter(a -> !a.getId().equals(current.getId()))
                .filter(a -> tenantId.equals(a.getTenantId()))
                .filter(a -> "COMPLETED".equals(a.getStatus()) && a.getCompletedAt() != null)
                .max(Comparator.comparing(VendorAssessment::getCompletedAt))
                .orElse(null);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assessmentId", assessmentId);
        if (previous == null) {
            out.put("available", false);
            out.put("answers", List.of());
            return out;
        }

        // ── the previous assessment, indexed ──────────────────────────────
        List<AssessmentQuestionInstance> prevQs = questionRepository.findByAssessmentIdOrderByOrderNo(previous.getId());
        Map<Long, AssessmentResponse> prevResp = new HashMap<>();
        for (AssessmentResponse r : responseRepository.findByAssessmentId(previous.getId())) {
            prevResp.put(r.getQuestionInstanceId(), r);
        }
        Map<Long, AssessmentOptionInstance> prevOptions = new HashMap<>();
        for (AssessmentOptionInstance o : optionRepository.findByQuestionInstanceIdInOrderByOrderNo(
                prevQs.stream().map(AssessmentQuestionInstance::getId).toList())) {
            prevOptions.put(o.getId(), o);
        }
        Map<Long, AssessmentQuestionInstance> byOriginal = new HashMap<>();
        Map<String, AssessmentQuestionInstance> byText = new HashMap<>();
        for (AssessmentQuestionInstance q : prevQs) {
            if (!prevResp.containsKey(q.getId())) continue;          // unanswered last time: nothing to offer
            if (q.getOriginalQuestionId() != null) byOriginal.putIfAbsent(q.getOriginalQuestionId(), q);
            byText.putIfAbsent(norm(q.getQuestionTextSnapshot()), q);
        }

        // ── the current assessment ────────────────────────────────────────
        List<AssessmentQuestionInstance> curQs = questionRepository.findByAssessmentIdOrderByOrderNo(assessmentId);
        Map<Long, List<AssessmentOptionInstance>> curOptions = new HashMap<>();
        for (AssessmentOptionInstance o : optionRepository.findByQuestionInstanceIdInOrderByOrderNo(
                curQs.stream().map(AssessmentQuestionInstance::getId).toList())) {
            curOptions.computeIfAbsent(o.getQuestionInstanceId(), k -> new ArrayList<>()).add(o);
        }

        List<Map<String, Object>> answers = new ArrayList<>();
        for (AssessmentQuestionInstance q : curQs) {
            AssessmentQuestionInstance match = q.getOriginalQuestionId() != null
                    ? byOriginal.get(q.getOriginalQuestionId()) : null;
            if (match == null) match = byText.get(norm(q.getQuestionTextSnapshot()));
            if (match == null) continue;
            AssessmentResponse r = prevResp.get(match.getId());
            Map<String, Object> a = carry(q, match, r, prevOptions, curOptions.getOrDefault(q.getId(), List.of()));
            if (a != null) answers.add(a);
        }

        out.put("available", !answers.isEmpty());
        out.put("previousAssessmentId", previous.getId());
        out.put("previousCompletedAt", previous.getCompletedAt());
        out.put("answers", answers);
        return out;
    }

    /** One question: what was answered, and the payload to answer the same now (null if it cannot be carried). */
    private Map<String, Object> carry(AssessmentQuestionInstance cur, AssessmentQuestionInstance prev, AssessmentResponse r,
                                      Map<Long, AssessmentOptionInstance> prevOptions, List<AssessmentOptionInstance> curOpts) {
        String type = cur.getResponseType() == null ? "" : cur.getResponseType().toUpperCase(Locale.ROOT);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("questionInstanceId", cur.getId());
        List<String> shown = new ArrayList<>();
        boolean carriable = true;

        if ("MULTI_CHOICE".equals(type)) {
            List<Long> prevIds = parseIds(r.getResponseText());
            List<Long> ids = new ArrayList<>();
            for (Long pid : prevIds) {
                AssessmentOptionInstance po = prevOptions.get(pid);
                AssessmentOptionInstance co = po == null ? null : sameOption(po, curOpts);
                if (po != null) shown.add(po.getOptionValue());
                if (co == null) carriable = false; else ids.add(co.getId());
            }
            if (prevIds.isEmpty()) carriable = false;
            payload.put("selectedOptionInstanceIds", ids);
        } else if (r.getSelectedOptionInstanceId() != null) {
            AssessmentOptionInstance po = prevOptions.get(r.getSelectedOptionInstanceId());
            AssessmentOptionInstance co = po == null ? null : sameOption(po, curOpts);
            if (po != null) shown.add(po.getOptionValue());
            if (co == null) carriable = false;
            else payload.put("selectedOptionInstanceId", co.getId());
            // A choice question may carry a free-text explanation alongside.
            if (r.getResponseText() != null && !r.getResponseText().isBlank()) payload.put("responseText", r.getResponseText());
        } else {
            String text = r.getResponseText();
            if (text == null || text.isBlank()) return null;
            shown.add(text);
            payload.put("responseText", text);
        }
        if (shown.isEmpty()) return null;

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("questionInstanceId", cur.getId());
        m.put("previousQuestionInstanceId", prev.getId());
        m.put("answer", String.join(", ", shown));
        if (r.getResponseText() != null && r.getSelectedOptionInstanceId() != null) m.put("explanation", r.getResponseText());
        m.put("reviewerVerdict", r.getReviewerStatus());
        m.put("answeredAt", r.getSubmittedAt());
        m.put("carriable", carriable);
        m.put("reason", carriable ? null : "The answer options changed since last time — answer this one afresh.");
        m.put("payload", carriable ? payload : null);
        return m;
    }

    private static AssessmentOptionInstance sameOption(AssessmentOptionInstance prev, List<AssessmentOptionInstance> cur) {
        if (prev.getOriginalOptionId() != null) {
            for (AssessmentOptionInstance o : cur) if (prev.getOriginalOptionId().equals(o.getOriginalOptionId())) return o;
        }
        String v = norm(prev.getOptionValue());
        for (AssessmentOptionInstance o : cur) if (norm(o.getOptionValue()).equals(v)) return o;
        return null;
    }

    private List<Long> parseIds(String json) {
        if (json == null || !json.trim().startsWith("[")) return List.of();
        try { return Arrays.asList(mapper.readValue(json, Long[].class)); }
        catch (Exception e) { return List.of(); }
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
