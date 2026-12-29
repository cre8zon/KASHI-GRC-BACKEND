package com.kashi.grc.vendor.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.domain.VendorRiskRubric;
import com.kashi.grc.vendor.domain.VendorTier;
import com.kashi.grc.vendor.repository.VendorRepository;
import com.kashi.grc.vendor.repository.VendorRiskRubricRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;

/**
 * The organisation's inherent-risk rubric, and the vendor's answers to its
 * yes/no factors.
 *
 * Editing the rubric is a vendor-programme decision: vendor.lifecycle.
 * Answering a vendor's factors is an edit to that vendor: vendor.lifecycle or
 * vendor.edit. Vendor-side users can do neither, whatever they hold.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VendorRiskRubricService {

    private static final String[] RUBRIC_PERMS = {"vendor.lifecycle"};
    private static final String[] FACTOR_PERMS = {"vendor.lifecycle", "vendor.edit"};
    private static final int MAX_FACTORS = 20;

    private final VendorRiskRubricRepository repository;
    private final VendorRiskRubricStore      store;
    private final VendorRiskService          riskService;
    private final VendorRepository           vendorRepository;
    private final VendorTierResolver         tierResolver;
    private final PermissionGate             permissionGate;
    private final UtilityService             utilityService;
    private final ObjectMapper               mapper;

    @Transactional(readOnly = true)
    public Map<String, Object> get() {
        Long tenantId = organisationTenant();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rubric", VendorRiskRubricStore.toMap(store.effective(tenantId)));
        out.put("default", VendorRiskRubricStore.toMap(VendorRiskRubricStore.DEFAULT));
        out.put("custom", store.isCustom(tenantId));
        return out;
    }

    @Transactional
    public Map<String, Object> save(Map<String, Object> body) {
        Long tenantId = organisationTenant();
        permissionGate.require(RUBRIC_PERMS);
        JsonNode n = mapper.valueToTree(body == null ? Map.of() : body);
        VendorRiskRubricStore.Rubric r = VendorRiskRubricStore.parse(n.has("rubric") ? n.get("rubric") : n);
        validate(r);
        String json;
        try { json = mapper.writeValueAsString(VendorRiskRubricStore.toMap(r)); }
        catch (Exception e) { throw new IllegalStateException(e); }

        VendorRiskRubric row = repository.findByTenantId(tenantId)
                .orElseGet(() -> VendorRiskRubric.builder().tenantId(tenantId).build());
        row.setRubricJson(json);
        row.setUpdatedByUserId(utilityService.getLoggedInDataContext().getId());
        repository.save(row);
        log.info("[RISK-RUBRIC] saved | tenant={} | factors={}", tenantId, r.factors().size());
        return get();
    }

    /** Back to the platform default. */
    @Transactional
    public Map<String, Object> reset() {
        Long tenantId = organisationTenant();
        permissionGate.require(RUBRIC_PERMS);
        repository.findByTenantId(tenantId).ifPresent(repository::delete);
        return get();
    }

    /** Re-score every vendor of the organisation under the current rubric. */
    @Transactional
    public Map<String, Object> recalculateAll() {
        Long tenantId = organisationTenant();
        permissionGate.require(RUBRIC_PERMS);
        int changed = 0, total = 0;
        for (Vendor v : vendorRepository.findAllForTenant(tenantId)) {
            if ("TERMINATED".equals(v.getStatus())) continue;
            total++;
            BigDecimal before = v.getCurrentRiskScore();
            BigDecimal after = riskService.calculate(tenantId, v.getDataAccessLevel(), v.getRiskClassification(),
                    v.getCriticality(), v.getIndustry(), v.getRiskFactorsJson());
            if (before == null || before.compareTo(after) != 0) {
                v.setCurrentRiskScore(after);
                vendorRepository.save(v);
                changed++;
            }
        }
        log.info("[RISK-RUBRIC] re-scored | tenant={} | vendors={} | changed={}", tenantId, total, changed);
        return Map.of("vendors", total, "changed", changed);
    }

    // ── one vendor ────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> profile(Long vendorId) {
        Vendor v = vendor(vendorId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("vendorId", v.getId());
        out.put("riskScore", v.getCurrentRiskScore());
        out.put("calculatedScore", riskService.calculate(v.getTenantId(), v.getDataAccessLevel(), v.getRiskClassification(),
                v.getCriticality(), v.getIndustry(), v.getRiskFactorsJson()));
        out.put("tierName", tierResolver.tierOf(v).map(VendorTier::getTierName).orElse(null));
        out.put("dataAccessLevel", v.getDataAccessLevel());
        out.put("riskClassification", v.getRiskClassification());
        out.put("criticality", v.getCriticality());
        out.put("industry", v.getIndustry());
        out.put("breakdown", riskService.breakdown(v));
        return out;
    }

    /** Saves the vendor's answers to the yes/no factors and re-scores it. */
    @Transactional
    public Map<String, Object> saveFactors(Long vendorId, Map<String, Object> answers) {
        permissionGate.require(FACTOR_PERMS);
        Vendor v = vendor(vendorId);
        Set<String> known = new HashSet<>();
        for (VendorRiskRubricStore.Factor f : store.effective(v.getTenantId()).factors()) known.add(f.key());
        Map<String, Boolean> clean = new TreeMap<>();
        if (answers != null) {
            for (Map.Entry<String, Object> e : answers.entrySet()) {
                if (known.contains(e.getKey())) clean.put(e.getKey(), Boolean.parseBoolean(String.valueOf(e.getValue())));
            }
        }
        try { v.setRiskFactorsJson(mapper.writeValueAsString(clean)); }
        catch (Exception e) { throw new IllegalStateException(e); }
        v.setCurrentRiskScore(riskService.calculate(v.getTenantId(), v.getDataAccessLevel(), v.getRiskClassification(),
                v.getCriticality(), v.getIndustry(), v.getRiskFactorsJson()));
        vendorRepository.save(v);
        return profile(vendorId);
    }

    // ── checks ────────────────────────────────────────────────────────────

    private static void validate(VendorRiskRubricStore.Rubric r) {
        for (Map<String, Double> table : List.of(r.dataAccessLevel(), r.riskClassification(), r.criticality())) {
            for (Double p : table.values()) {
                if (p == null || p < 0 || p > 100) throw bad("Points must be between 0 and 100");
            }
        }
        for (Double p : r.industry().values()) {
            if (p == null || p < -50 || p > 50) throw bad("Industry adjustments must be between -50 and 50");
        }
        if (r.factors().size() > MAX_FACTORS) throw bad("At most " + MAX_FACTORS + " extra factors");
        Set<String> keys = new HashSet<>();
        for (VendorRiskRubricStore.Factor f : r.factors()) {
            if (!f.key().matches("[a-z0-9_]{2,40}")) throw bad("Factor keys use lower-case letters, digits and _ (" + f.key() + ")");
            if (!keys.add(f.key())) throw bad("Factor " + f.key() + " appears twice");
            if (f.label().length() > 120) throw bad("Factor labels are at most 120 characters");
            if (f.points() < -50 || f.points() > 50) throw bad("Factor points must be between -50 and 50");
        }
    }

    private Long organisationTenant() {
        User me = utilityService.getLoggedInDataContext();
        if (me.getVendorId() != null) {
            throw new BusinessException("FORBIDDEN", "Only the organisation manages its risk rubric", HttpStatus.FORBIDDEN);
        }
        return me.getTenantId();
    }

    private Vendor vendor(Long vendorId) {
        Long tenantId = organisationTenant();
        return vendorRepository.findByIdAndTenantIdAndIsDeletedFalse(vendorId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("Vendor", vendorId));
    }

    private static BusinessException bad(String msg) {
        return new BusinessException("RISK_RUBRIC_INVALID", msg, HttpStatus.BAD_REQUEST);
    }
}
