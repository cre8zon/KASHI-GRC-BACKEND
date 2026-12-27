package com.kashi.grc.vendor.monitoring.service;

import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.library.service.VendorLibraryService;
import com.kashi.grc.vendor.monitoring.domain.VendorRatingsConfig;
import com.kashi.grc.vendor.monitoring.domain.VendorSecurityRating;
import com.kashi.grc.vendor.monitoring.repository.VendorRatingsConfigRepository;
import com.kashi.grc.vendor.monitoring.repository.VendorSecurityRatingRepository;
import com.kashi.grc.vendor.repository.VendorRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * The organisation's ratings-provider settings, and reading a vendor's rating.
 * Settings need vendor.lifecycle. The key is write-only: reads return the
 * provider, whether a key is saved, and its last four characters.
 */
@Service
@RequiredArgsConstructor
public class VendorRatingsService {

    public static final Set<String> PROVIDERS = Set.of("SECURITYSCORECARD", "UPGUARD");
    private static final String[] MANAGE = {"vendor.lifecycle"};

    private final VendorRatingsConfigRepository  configRepository;
    private final VendorSecurityRatingRepository ratingRepository;
    private final VendorRepository               vendorRepository;
    private final RatingsProviderClient          client;
    private final PermissionGate                 permissionGate;
    private final UtilityService                 utilityService;

    @Transactional(readOnly = true)
    public Map<String, Object> settings() {
        Long tenantId = organisationTenant();
        return view(configRepository.findByTenantId(tenantId).orElse(null));
    }

    @Transactional
    public Map<String, Object> save(Map<String, Object> body) {
        Long tenantId = organisationTenant();
        permissionGate.require(MANAGE);
        String provider = String.valueOf(body.getOrDefault("provider", "")).trim().toUpperCase(Locale.ROOT);
        if (!PROVIDERS.contains(provider)) throw bad("Choose SecurityScorecard or UpGuard");
        String key = body.get("apiKey") == null ? null : String.valueOf(body.get("apiKey")).trim();

        VendorRatingsConfig c = configRepository.findByTenantId(tenantId).orElse(null);
        boolean providerChanged = c != null && !provider.equals(c.getProvider());
        if (c == null || providerChanged) {
            if (key == null || key.isEmpty()) throw bad("Enter the API key from your " + label(provider) + " account");
        }
        if (c == null) c = VendorRatingsConfig.builder().tenantId(tenantId).provider(provider).apiKey(key).build();
        c.setProvider(provider);
        if (key != null && !key.isEmpty()) {
            if (key.length() > 500) throw bad("That does not look like an API key");
            c.setApiKey(key);
        }
        if (body.containsKey("enabled")) c.setEnabled(Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
        if (body.containsKey("alertBelowScore")) {
            Object raw = body.get("alertBelowScore");
            Integer v = raw == null || String.valueOf(raw).isBlank() ? null : Integer.valueOf(String.valueOf(raw).trim());
            int max = "UPGUARD".equals(provider) ? 950 : 100;
            if (v != null && (v < 0 || v > max)) throw bad("The alert threshold is a score from 0 to " + max);
            c.setAlertBelowScore(v);
        }
        c.setUpdatedByUserId(utilityService.getLoggedInDataContext().getId());
        configRepository.save(c);
        return view(c);
    }

    @Transactional
    public void remove() {
        Long tenantId = organisationTenant();
        permissionGate.require(MANAGE);
        configRepository.findByTenantId(tenantId).ifPresent(configRepository::delete);
    }

    /** Tries the saved key on one domain (a vendor's, or the given one) — nothing is stored. */
    @Transactional(readOnly = true)
    public Map<String, Object> test(String domain) {
        Long tenantId = organisationTenant();
        permissionGate.require(MANAGE);
        VendorRatingsConfig c = configRepository.findByTenantId(tenantId)
                .orElseThrow(() -> bad("Save a provider and key first"));
        String d = VendorLibraryService.domainOf(domain);
        if (d == null) {
            d = vendorRepository.findAllForTenant(tenantId).stream()
                    .map(v -> VendorLibraryService.domainOf(v.getWebsite())).filter(Objects::nonNull)
                    .findFirst().orElse(null);
        }
        if (d == null) throw bad("Give a domain to test with — no vendor has a website yet");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("domain", d);
        try {
            Optional<RatingsProviderClient.Rating> r = client.rating(c.getProvider(), c.getApiKey(), d);
            out.put("ok", true);
            out.put("rated", r.isPresent());
            r.ifPresent(x -> { out.put("score", x.score()); out.put("grade", x.grade()); out.put("scaleMax", x.scaleMax()); });
            if (r.isEmpty()) out.put("message", "The key works, but " + label(c.getProvider()) + " has no rating for " + d
                    + ("SECURITYSCORECARD".equals(c.getProvider()) ? " in your portfolios." : "."));
        } catch (RatingsProviderClient.KeyRejectedException e) {
            out.put("ok", false);
            out.put("message", label(c.getProvider()) + ": " + e.getMessage());
        }
        return out;
    }

    /** Latest rating for a vendor, or null. */
    @Transactional(readOnly = true)
    public Map<String, Object> latest(Long tenantId, Long vendorId) {
        return ratingRepository.findFirstByTenantIdAndVendorIdOrderByCheckedAtDesc(tenantId, vendorId)
                .map(this::ratingView).orElse(null);
    }

    Map<String, Object> ratingView(VendorSecurityRating r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("provider", r.getProvider());
        m.put("providerLabel", label(r.getProvider()));
        m.put("score", r.getScore());
        m.put("grade", r.getGrade());
        m.put("scaleMax", r.getScaleMax());
        m.put("profileUrl", r.getProfileUrl());
        m.put("checkedAt", r.getCheckedAt());
        return m;
    }

    static String label(String provider) {
        return "UPGUARD".equals(provider) ? "UpGuard" : "SecurityScorecard";
    }

    private Map<String, Object> view(VendorRatingsConfig c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("providers", List.of(
                Map.of("key", "SECURITYSCORECARD", "label", "SecurityScorecard", "scaleMax", 100),
                Map.of("key", "UPGUARD", "label", "UpGuard", "scaleMax", 950)));
        if (c == null) {
            m.put("configured", false);
            return m;
        }
        m.put("configured", true);
        m.put("provider", c.getProvider());
        m.put("enabled", c.isEnabled());
        m.put("alertBelowScore", c.getAlertBelowScore());
        String k = c.getApiKey();
        m.put("keyHint", k == null || k.length() < 8 ? "saved" : "…" + k.substring(k.length() - 4));
        m.put("updatedAt", c.getUpdatedAt());
        return m;
    }

    private Long organisationTenant() {
        User me = utilityService.getLoggedInDataContext();
        if (me.getVendorId() != null) {
            throw new BusinessException("FORBIDDEN", "Ratings settings belong to the organisation", HttpStatus.FORBIDDEN);
        }
        return me.getTenantId();
    }

    private static BusinessException bad(String msg) {
        return new BusinessException("RATINGS_SETTINGS_INVALID", msg, HttpStatus.BAD_REQUEST);
    }
}
