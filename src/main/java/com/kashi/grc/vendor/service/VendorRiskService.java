package com.kashi.grc.vendor.service;

import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.domain.RiskTemplateMapping;
import com.kashi.grc.vendor.dto.response.RiskScoreResponse;
import com.kashi.grc.vendor.repository.RiskTemplateMappingRepository;
import com.kashi.grc.vendor.repository.VendorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class VendorRiskService {

    private final VendorRepository vendorRepository;
    private final RiskTemplateMappingRepository mappingRepository;
    private final VendorRiskRubricStore rubricStore;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;

    @Transactional
    public RiskScoreResponse calculateAndPersist(Vendor vendor) {
        BigDecimal score = calculate(vendor.getTenantId(),
                vendor.getDataAccessLevel(), vendor.getRiskClassification(),
                vendor.getCriticality(), vendor.getIndustry(), vendor.getRiskFactorsJson());
        BigDecimal previous = vendor.getCurrentRiskScore();
        vendor.setCurrentRiskScore(score);
        vendorRepository.save(vendor);

        // Derive tier label from the DB mapping rows — single source of truth.
        // findAllByScore returns all rows whose range covers this score;
        // they all share the same tierLabel so grabbing the first is sufficient.
        List<RiskTemplateMapping> matches = mappingRepository.findAllByScore(score);
        String tierLabel = matches.isEmpty() ? null : matches.get(0).getTierLabel();

        Map<String, Object> recommendedTier     = null;
        Map<String, Object> recommendedTemplate = null;
        if (!matches.isEmpty()) {
            var m = matches.get(0);
            recommendedTier = Map.of(
                    "tierId",    m.getTierId() != null ? m.getTierId() : 0,
                    "tierLabel", tierLabel != null ? tierLabel : "");
            recommendedTemplate = Map.of("templateId", m.getTemplateId());
        }

        return RiskScoreResponse.builder()
                .vendorId(vendor.getId()).vendorName(vendor.getName())
                .previousRiskScore(previous).newRiskScore(score)
                // Tier label comes from DB — no hardcoded boundaries here
                .riskClassification(tierLabel != null ? tierLabel : classifyScoreFallback(score))
                .scoreBreakdown(breakdown(vendor))
                .recommendedTier(recommendedTier).recommendedTemplate(recommendedTemplate)
                .build();
    }

    /** The platform-default rubric — for callers with no organisation in hand. */
    public BigDecimal calculate(String dal, String rc, String criticality, String industry) {
        return score(VendorRiskRubricStore.DEFAULT, dal, rc, criticality, industry, null);
    }

    /**
     * The organisation's own rubric (or the default when it has none), plus
     * its yes/no factors answered on the vendor ({@code factorsJson}).
     */
    public BigDecimal calculate(Long tenantId, String dal, String rc, String criticality, String industry, String factorsJson) {
        return score(rubricStore.effective(tenantId), dal, rc, criticality, industry, factorsJson);
    }

    private BigDecimal score(VendorRiskRubricStore.Rubric r, String dal, String rc, String crit, String industry, String factorsJson) {
        double score = pick(r.dataAccessLevel(), dal, true)
                + pick(r.riskClassification(), rc, true)
                + pick(r.criticality(), crit, true)
                + pick(r.industry(), industry, false);
        Map<String, Boolean> answered = factorAnswers(factorsJson);
        for (VendorRiskRubricStore.Factor f : r.factors()) {
            if (Boolean.TRUE.equals(answered.get(f.key()))) score += f.points();
        }
        score = Math.max(0, Math.min(100, score));
        return BigDecimal.valueOf(score).setScale(2, RoundingMode.HALF_UP);
    }

    /** Points for one answer; profile codes compare upper-cased, industry as stored ("Finance"). */
    private static double pick(Map<String, Double> table, String value, boolean code) {
        if (value == null || value.isBlank()) return 0.0;
        Double p = table.get(code ? value.trim().toUpperCase(java.util.Locale.ROOT) : value.trim());
        if (p == null && !code) {
            for (Map.Entry<String, Double> e : table.entrySet()) {
                if (e.getKey().equalsIgnoreCase(value.trim())) { p = e.getValue(); break; }
            }
        }
        return p == null ? 0.0 : p;
    }

    private Map<String, Boolean> factorAnswers(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Map<String, Boolean> out = new java.util.HashMap<>();
            mapper.readTree(json).fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asBoolean(false)));
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    /**
     * Fallback classification used only when no risk_template_mapping rows exist yet
     * (e.g. fresh install before the platform admin has saved any mappings).
     * This should never be called in a configured system — the DB rows are the
     * source of truth for tier boundaries.
     */
    private String classifyScoreFallback(BigDecimal score) {
        log.warn("[RISK] No mapping rows found for score={} — using fallback classification. " +
                "Configure risk-template-mappings to remove this warning.", score);
        double v = score.doubleValue();
        if (v > 75) return "CRITICAL";
        if (v > 50) return "HIGH";
        if (v > 25) return "MEDIUM";
        return "LOW";
    }

    /** Points from each part of the vendor's profile, under the organisation's rubric. */
    public Map<String, Object> breakdown(Vendor v) {
        VendorRiskRubricStore.Rubric r = rubricStore.effective(v.getTenantId());
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("dataAccessLevelScore", pick(r.dataAccessLevel(), v.getDataAccessLevel(), true));
        b.put("riskClassificationScore", pick(r.riskClassification(), v.getRiskClassification(), true));
        b.put("criticalityScore", pick(r.criticality(), v.getCriticality(), true));
        b.put("industryModifier", pick(r.industry(), v.getIndustry(), false));
        Map<String, Boolean> answered = factorAnswers(v.getRiskFactorsJson());
        List<Map<String, Object>> factors = new java.util.ArrayList<>();
        for (VendorRiskRubricStore.Factor f : r.factors()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("key", f.key());
            fm.put("label", f.label());
            fm.put("points", f.points());
            fm.put("checked", Boolean.TRUE.equals(answered.get(f.key())));
            factors.add(fm);
        }
        b.put("factors", factors);
        b.put("customRubric", rubricStore.isCustom(v.getTenantId()));
        return b;
    }
}