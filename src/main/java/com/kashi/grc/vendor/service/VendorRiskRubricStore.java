package com.kashi.grc.vendor.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kashi.grc.vendor.repository.VendorRiskRubricRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Reads an organisation's risk rubric, or the platform default.
 *
 * Kept apart from VendorRiskService and VendorRiskRubricService so the
 * scorer and the rubric editor (which re-scores every vendor) do not depend
 * on each other.
 *
 * The DEFAULT is exactly the weights the score has always used, so an
 * organisation that never opens the rubric sees no change.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VendorRiskRubricStore {

    /** A rubric: points per answer for each profile field, and yes/no factors. */
    public record Rubric(Map<String, Double> dataAccessLevel,
                         Map<String, Double> riskClassification,
                         Map<String, Double> criticality,
                         Map<String, Double> industry,
                         List<Factor> factors) {}

    public record Factor(String key, String label, double points) {}

    public static final Rubric DEFAULT = new Rubric(
            ordered("RESTRICTED", 40.0, "CONFIDENTIAL", 35.0, "INTERNAL", 25.0, "PUBLIC", 10.0, "NONE", 0.0),
            ordered("CRITICAL", 30.0, "HIGH", 22.5, "MEDIUM", 15.0, "LOW", 7.5),
            // MISSION_CRITICAL is what the onboarding form stores; CRITICAL is
            // the older value. Both score as the top band.
            ordered("MISSION_CRITICAL", 30.0, "CRITICAL", 30.0, "HIGH", 22.5, "MEDIUM", 15.0, "LOW", 7.5),
            ordered("Healthcare", 5.0, "Finance", 5.0, "Retail", 2.0, "Consulting", -2.0),
            List.of());

    private final VendorRiskRubricRepository repository;
    private final ObjectMapper mapper;

    public Rubric effective(Long tenantId) {
        if (tenantId == null) return DEFAULT;
        return repository.findByTenantId(tenantId).map(r -> {
            try {
                return parse(mapper.readTree(r.getRubricJson()));
            } catch (Exception e) {
                log.warn("[RISK-RUBRIC] tenant {} rubric unreadable, using default: {}", tenantId, e.getMessage());
                return DEFAULT;
            }
        }).orElse(DEFAULT);
    }

    public boolean isCustom(Long tenantId) {
        return tenantId != null && repository.findByTenantId(tenantId).isPresent();
    }

    /** Lenient read: a missing section falls back to the default's. */
    public static Rubric parse(JsonNode n) {
        return new Rubric(
                points(n.path("dataAccessLevel"), DEFAULT.dataAccessLevel()),
                points(n.path("riskClassification"), DEFAULT.riskClassification()),
                points(n.path("criticality"), DEFAULT.criticality()),
                points(n.path("industry"), DEFAULT.industry()),
                factors(n.path("factors")));
    }

    public static Map<String, Object> toMap(Rubric r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dataAccessLevel", r.dataAccessLevel());
        m.put("riskClassification", r.riskClassification());
        m.put("criticality", r.criticality());
        m.put("industry", r.industry());
        List<Map<String, Object>> fs = new ArrayList<>();
        for (Factor f : r.factors()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("key", f.key());
            fm.put("label", f.label());
            fm.put("points", f.points());
            fs.add(fm);
        }
        m.put("factors", fs);
        return m;
    }

    private static Map<String, Double> points(JsonNode n, Map<String, Double> fallback) {
        if (!n.isObject()) return fallback;
        Map<String, Double> out = new LinkedHashMap<>();
        n.fields().forEachRemaining(e -> { if (e.getValue().isNumber()) out.put(e.getKey(), e.getValue().asDouble()); });
        return out;
    }

    private static List<Factor> factors(JsonNode n) {
        if (!n.isArray()) return List.of();
        List<Factor> out = new ArrayList<>();
        for (JsonNode f : n) {
            String key = f.path("key").asText("").trim();
            String label = f.path("label").asText("").trim();
            if (key.isEmpty() || label.isEmpty()) continue;
            out.add(new Factor(key, label, f.path("points").asDouble(0)));
        }
        return out;
    }

    private static Map<String, Double> ordered(Object... kv) {
        Map<String, Double> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (Double) kv[i + 1]);
        return Collections.unmodifiableMap(m);
    }
}
