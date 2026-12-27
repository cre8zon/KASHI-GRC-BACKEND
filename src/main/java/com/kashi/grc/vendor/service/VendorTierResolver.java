package com.kashi.grc.vendor.service;

import com.kashi.grc.vendor.domain.RiskTemplateMapping;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.domain.VendorTier;
import com.kashi.grc.vendor.repository.RiskTemplateMappingRepository;
import com.kashi.grc.vendor.repository.VendorTierRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/**
 * Which tier a vendor is in — the one place that answers it.
 *
 * A vendor's tier_id is never written by onboarding: the tier has always been
 * DERIVED from the risk score through the risk-to-template mappings (global
 * rows, each naming a tier). Tiers themselves belong to an organisation. So:
 *
 *   1. The vendor's own tier_id, when set (bulk import may set it from the
 *      spreadsheet's Tier column) and it belongs to this organisation.
 *   2. Otherwise the mapping for the vendor's score → its tier. If this
 *      organisation has a tier of the same name, that one wins — an
 *      organisation that defined "Tier 1" with its own re-assessment
 *      frequency means its own. Failing that, the mapped tier row itself.
 *
 * Re-assessment frequency and the SOC 2 / ISO 27001 requirements are read off
 * whatever this returns, so the due list and the approval check can never
 * disagree about a vendor's tier.
 */
@Service
@RequiredArgsConstructor
public class VendorTierResolver {

    private final VendorTierRepository          tierRepository;
    private final RiskTemplateMappingRepository mappingRepository;

    public Optional<VendorTier> tierOf(Vendor v) {
        if (v == null) return Optional.empty();
        if (v.getTierId() != null) {
            Optional<VendorTier> own = tierRepository.findByIdAndTenantId(v.getTierId(), v.getTenantId());
            if (own.isPresent()) return own;
        }
        if (v.getCurrentRiskScore() == null) return Optional.empty();
        Optional<RiskTemplateMapping> mapping = mappingRepository.findByScore(v.getCurrentRiskScore());
        if (mapping.isEmpty() || mapping.get().getTierId() == null) return Optional.empty();
        Optional<VendorTier> mapped = tierRepository.findById(mapping.get().getTierId());
        String name = mapped.map(VendorTier::getTierName).orElse(mapping.get().getTierLabel());
        if (name != null) {
            Optional<VendorTier> sameName = byName(v.getTenantId(), name);
            if (sameName.isPresent()) return sameName;
        }
        return mapped;
    }

    /** This organisation's tier with that name, ignoring case. */
    public Optional<VendorTier> byName(Long tenantId, String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        List<VendorTier> tiers = tierRepository.findByTenantId(tenantId);
        String n = name.trim();
        return tiers.stream().filter(t -> t.getTierName() != null && t.getTierName().trim().equalsIgnoreCase(n)).findFirst();
    }
}
