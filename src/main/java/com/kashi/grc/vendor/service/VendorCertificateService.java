package com.kashi.grc.vendor.service;

import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.time.TimeZoneService;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.document.domain.Document;
import com.kashi.grc.document.repository.DocumentRepository;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.domain.VendorCertificate;
import com.kashi.grc.vendor.domain.VendorTier;
import com.kashi.grc.vendor.repository.VendorCertificateRepository;
import com.kashi.grc.vendor.repository.VendorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * SOC 2 reports and ISO 27001 certificates on a vendor, and the rule that
 * gives the tier's "requires SOC 2 / ISO 27001" flags teeth.
 *
 * ── WHO MAY DO WHAT ───────────────────────────────────────────────────────
 *   read    anyone in the organisation; the vendor's own users for their vendor
 *   manage  the organisation's vendor managers (vendor.lifecycle), or the
 *           vendor's own users for their own vendor — they hold the file
 *
 * ── THE RULE ──────────────────────────────────────────────────────────────
 * When the vendor's tier requires a standard, a certificate of that standard
 * must be on file and not expired (expiry judged in the organisation's own
 * time zone) before the organisation's CISO can approve the final risk
 * rating. SOC 2 Type 1 or Type 2 both satisfy "SOC 2"; the list shows which.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VendorCertificateService {

    public static final Set<String> TYPES = Set.of("SOC2_TYPE1", "SOC2_TYPE2", "ISO27001");
    private static final int EXPIRING_DAYS = 60;
    private static final String[] MANAGE_PERMS = {"vendor.lifecycle"};

    private final VendorCertificateRepository certificateRepository;
    private final VendorRepository            vendorRepository;
    private final DocumentRepository          documentRepository;
    private final VendorTierResolver          tierResolver;
    private final UtilityService              utilityService;
    private final PermissionGate              permissionGate;
    private final TimeZoneService             zones;

    public record CertificateRequest(String certificateType, String issuedBy, LocalDate issuedOn,
                                     LocalDate expiresOn, Long documentId, String notes) {}

    // ── read ──────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(Long vendorId) {
        Vendor v = readableVendor(vendorId);
        List<VendorCertificate> certs = certificateRepository
                .findByTenantIdAndVendorIdAndIsDeletedFalseOrderByExpiresOnDesc(v.getTenantId(), v.getId());
        Map<Long, Document> docs = documentsOf(certs);
        LocalDate today = today(v.getTenantId());
        List<Map<String, Object>> out = new ArrayList<>(certs.size());
        for (VendorCertificate c : certs) out.add(view(c, docs.get(c.getDocumentId()), today));
        return out;
    }

    /** What the vendor's tier requires and whether each is met — the review page's checklist. */
    @Transactional(readOnly = true)
    public Map<String, Object> requirementStatus(Long vendorId) {
        return status(readableVendor(vendorId));
    }

    // ── write ─────────────────────────────────────────────────────────────

    @Transactional
    public Map<String, Object> add(Long vendorId, CertificateRequest req) {
        Vendor v = manageableVendor(vendorId);
        String type = req == null || req.certificateType() == null ? "" : req.certificateType().trim().toUpperCase();
        if (!TYPES.contains(type)) {
            throw new BusinessException("CERTIFICATE_TYPE_INVALID",
                    "Choose SOC 2 Type 1, SOC 2 Type 2 or ISO 27001.");
        }
        if (req.expiresOn() == null) {
            throw new BusinessException("CERTIFICATE_EXPIRY_REQUIRED",
                    "Add the date the certificate or report stops being valid.");
        }
        if (req.issuedOn() != null && req.expiresOn().isBefore(req.issuedOn())) {
            throw new BusinessException("CERTIFICATE_DATES_INVALID", "The expiry date is before the issue date.");
        }
        if (req.documentId() == null) {
            throw new BusinessException("CERTIFICATE_FILE_REQUIRED", "Attach the certificate or report file.");
        }
        Document doc = documentRepository.findById(req.documentId())
                .filter(d -> Objects.equals(d.getTenantId(), v.getTenantId()))
                .orElseThrow(() -> new BusinessException("CERTIFICATE_FILE_NOT_FOUND",
                        "The attached file was not found. Upload it again."));

        VendorCertificate c = certificateRepository.save(VendorCertificate.builder()
                .tenantId(v.getTenantId())
                .vendorId(v.getId())
                .certificateType(type)
                .issuedBy(trim(req.issuedBy(), 255))
                .issuedOn(req.issuedOn())
                .expiresOn(req.expiresOn())
                .documentId(doc.getId())
                .notes(trim(req.notes(), 2000))
                .uploadedBy(utilityService.getLoggedInDataContext().getId())
                .build());
        log.info("[VENDOR-CERT] added | vendorId={} | type={} | expires={} | certId={}",
                v.getId(), type, req.expiresOn(), c.getId());
        return view(c, doc, today(v.getTenantId()));
    }

    @Transactional
    public void remove(Long vendorId, Long certificateId) {
        Vendor v = manageableVendor(vendorId);
        VendorCertificate c = certificateRepository.findByIdAndTenantIdAndIsDeletedFalse(certificateId, v.getTenantId())
                .filter(x -> Objects.equals(x.getVendorId(), v.getId()))
                .orElseThrow(() -> new ResourceNotFoundException("VendorCertificate", certificateId));
        c.setDeleted(true);
        certificateRepository.save(c);
        log.info("[VENDOR-CERT] removed | vendorId={} | certId={}", v.getId(), certificateId);
    }

    // ── the approval rule ─────────────────────────────────────────────────

    /**
     * Refuses the CISO's final approval while a certificate the vendor's tier
     * requires is missing or expired. Called by the approval endpoints; the
     * message names what is missing so the CISO knows what to ask for.
     */
    @Transactional(readOnly = true)
    public void requireForApproval(Long tenantId, Long vendorId) {
        Vendor v = vendorRepository.findByIdAndTenantIdAndIsDeletedFalse(vendorId, tenantId).orElse(null);
        if (v == null) return;                       // nothing to judge against; the assessment's own checks apply
        Map<String, Object> s = status(v);
        if (Boolean.TRUE.equals(s.get("allMet"))) return;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> reqs = (List<Map<String, Object>>) s.get("requirements");
        String missing = reqs.stream()
                .filter(r -> !Boolean.TRUE.equals(r.get("met")))
                .map(r -> r.get("label") + ("EXPIRED".equals(r.get("problem")) ? " (expired)" : " (missing)"))
                .collect(Collectors.joining(", "));
        throw new BusinessException("CERTIFICATE_REQUIRED",
                v.getName() + "'s tier requires a current " + missing
                        + ". Add it on the vendor's Certificates tab, then approve.",
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    // ── internals ─────────────────────────────────────────────────────────

    private Map<String, Object> status(Vendor v) {
        Optional<VendorTier> tier = tierResolver.tierOf(v);
        LocalDate today = today(v.getTenantId());
        List<VendorCertificate> certs = certificateRepository
                .findByTenantIdAndVendorIdAndIsDeletedFalseOrderByExpiresOnDesc(v.getTenantId(), v.getId());

        List<Map<String, Object>> reqs = new ArrayList<>();
        if (tier.isPresent() && tier.get().isRequiresSoc2()) {
            reqs.add(requirement("SOC2", "SOC 2 report", certs, Set.of("SOC2_TYPE1", "SOC2_TYPE2"), today));
        }
        if (tier.isPresent() && tier.get().isRequiresIso27001()) {
            reqs.add(requirement("ISO27001", "ISO 27001 certificate", certs, Set.of("ISO27001"), today));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("vendorId", v.getId());
        m.put("tierName", tier.map(VendorTier::getTierName).orElse(null));
        m.put("requirements", reqs);
        m.put("allMet", reqs.stream().allMatch(r -> Boolean.TRUE.equals(r.get("met"))));
        return m;
    }

    private Map<String, Object> requirement(String standard, String label, List<VendorCertificate> certs,
                                            Set<String> types, LocalDate today) {
        // Latest expiry first (repository order), so the best candidate is the first match.
        Optional<VendorCertificate> best = certs.stream().filter(c -> types.contains(c.getCertificateType())).findFirst();
        boolean met = best.isPresent() && !best.get().getExpiresOn().isBefore(today);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("standard", standard);
        r.put("label", label);
        r.put("met", met);
        r.put("problem", met ? null : best.isPresent() ? "EXPIRED" : "MISSING");
        r.put("certificateId", best.map(VendorCertificate::getId).orElse(null));
        r.put("certificateType", best.map(VendorCertificate::getCertificateType).orElse(null));
        r.put("expiresOn", best.map(VendorCertificate::getExpiresOn).orElse(null));
        return r;
    }

    private Map<String, Object> view(VendorCertificate c, Document doc, LocalDate today) {
        long days = ChronoUnit.DAYS.between(today, c.getExpiresOn());
        String state = days < 0 ? "EXPIRED" : days <= EXPIRING_DAYS ? "EXPIRING" : "VALID";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("certificateId", c.getId());
        m.put("vendorId", c.getVendorId());
        m.put("certificateType", c.getCertificateType());
        m.put("issuedBy", c.getIssuedBy());
        m.put("issuedOn", c.getIssuedOn());
        m.put("expiresOn", c.getExpiresOn());
        m.put("daysToExpiry", days);
        m.put("state", state);
        m.put("documentId", c.getDocumentId());
        m.put("fileName", doc != null ? doc.getFileName() : null);
        m.put("notes", c.getNotes());
        m.put("uploadedBy", c.getUploadedBy());
        m.put("createdAt", c.getCreatedAt());
        return m;
    }

    private Map<Long, Document> documentsOf(List<VendorCertificate> certs) {
        List<Long> ids = certs.stream().map(VendorCertificate::getDocumentId).filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        return documentRepository.findAllById(ids).stream().collect(Collectors.toMap(Document::getId, Function.identity()));
    }

    /** Organisation users of the tenant, or the vendor's own users. */
    private Vendor readableVendor(Long vendorId) {
        User me = utilityService.getLoggedInDataContext();
        Vendor v = vendorRepository.findByIdAndTenantIdAndIsDeletedFalse(vendorId, me.getTenantId())
                .orElseThrow(() -> new ResourceNotFoundException("Vendor", vendorId));
        if (me.getVendorId() != null && !me.getVendorId().equals(v.getId())) {
            throw new ResourceNotFoundException("Vendor", vendorId);
        }
        return v;
    }

    /** Vendor managers of the organisation, or the vendor's own users for their own vendor. */
    private Vendor manageableVendor(Long vendorId) {
        Vendor v = readableVendor(vendorId);
        User me = utilityService.getLoggedInDataContext();
        if (me.getVendorId() == null) permissionGate.require(MANAGE_PERMS);
        return v;
    }

    private LocalDate today(Long tenantId) {
        return LocalDate.now(zones.forTenant(tenantId));
    }

    private static String trim(String s, int max) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        return t.length() > max ? t.substring(0, max) : t;
    }
}
