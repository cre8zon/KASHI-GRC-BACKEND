package com.kashi.grc.vendor.library.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kashi.grc.common.dto.PaginatedResponse;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.repository.DbRepository;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.tenant.repository.TenantRepository;
import com.kashi.grc.trustcenter.domain.TrustCenter;
import com.kashi.grc.trustcenter.repository.TrustCenterRepository;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.library.domain.VendorLibraryEntry;
import com.kashi.grc.vendor.library.repository.VendorLibraryEntryRepository;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.*;

/**
 * The Vendor Library: a platform-wide catalogue of suppliers' public facts.
 *
 * Who can do what
 *  - Organisation users (not vendor-side users) browse PUBLISHED entries and
 *    onboard a vendor from one.
 *  - The platform creates, edits, publishes and retires entries, runs the AI
 *    enrichment and links an entry to the KashiGuard organisation that is the
 *    vendor (the network).
 *
 * How it fills up — the three sources the established tools use:
 *  1. Seeded by the platform (SEEDED), enriched by AI with a person approving.
 *  2. Onboarding: a vendor onboarded with a website that matches no entry
 *     creates a DRAFT entry (ONBOARDING) holding only its name and domain —
 *     public facts, never the organisation's own data. The platform reviews
 *     and publishes it.
 *  3. The network: an entry linked to a KashiGuard organisation with a
 *     published trust centre points every organisation at it.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VendorLibraryService {

    public static final Set<String> STATUSES = Set.of("DRAFT", "PUBLISHED", "RETIRED");
    public static final List<String> CERTIFICATIONS = List.of(
            "SOC2_TYPE2", "SOC2_TYPE1", "ISO27001", "ISO27701", "ISO27017", "ISO27018", "ISO22301",
            "PCI_DSS", "HIPAA", "CSA_STAR", "FEDRAMP", "C5", "TISAX", "CERT_IN_EMPANELLED");
    private static final Set<String> DATA_ACCESS = Set.of("NONE", "PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");

    private final VendorLibraryEntryRepository repository;
    private final TrustCenterRepository        trustCenterRepository;
    private final TenantRepository             tenantRepository;
    private final DbRepository                 dbRepository;
    private final UtilityService               utilityService;
    private final PermissionGate               permissionGate;
    private final ObjectMapper                 mapper;

    @Value("${kashi.app.base-url:http://localhost:3000}")
    private String appBaseUrl;

    // ── reading ───────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public PaginatedResponse<Map<String, Object>> list(Map<String, String> params) {
        boolean platform = readerIsPlatform();
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        Set<Long> mine = platform ? Set.of() : repository.entryIdsUsedByTenant(tenantId);
        String status   = upper(params.get("status"));
        String category = upper(params.get("category"));
        String network  = params.get("onKashiGuard");

        return dbRepository.findAll(
                VendorLibraryEntry.class,
                utilityService.getpageDetails(params),
                (cb, root) -> {
                    List<Predicate> where = new ArrayList<>();
                    where.add(cb.isFalse(root.get("isDeleted")));
                    if (!platform) where.add(cb.equal(root.get("status"), "PUBLISHED"));
                    else if (status != null) where.add(cb.equal(root.get("status"), status));
                    if (category != null) where.add(cb.equal(root.get("category"), category));
                    if ("true".equalsIgnoreCase(network)) where.add(cb.isNotNull(root.get("networkTenantId")));
                    return where;
                },
                (cb, root) -> Map.of(
                        "name",     root.get("name"),
                        "domain",   root.get("domain"),
                        "category", root.get("category"),
                        "status",   root.get("status"),
                        "certifications", root.get("certifications")),
                e -> view(e, platform, mine));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(Long id) {
        boolean platform = readerIsPlatform();
        VendorLibraryEntry e = load(id);
        if (!platform && !"PUBLISHED".equals(e.getStatus())) throw new ResourceNotFoundException("VendorLibraryEntry", id);
        Set<Long> mine = platform ? Set.of()
                : repository.entryIdsUsedByTenant(utilityService.getLoggedInDataContext().getTenantId());
        return view(e, platform, mine);
    }

    // ── platform: writing ─────────────────────────────────────────────────

    @Transactional
    public Map<String, Object> create(Map<String, Object> body) {
        permissionGate.requirePlatform();
        String name = text(body.get("name"));
        String website = text(body.get("website"));
        if (name == null) throw bad("LIBRARY_NAME_REQUIRED", "Give the vendor a name");
        String domain = domainOf(website != null ? website : text(body.get("domain")));
        if (domain == null) throw bad("LIBRARY_DOMAIN_REQUIRED", "Give the vendor's website, e.g. https://example.com");
        if (repository.findByDomainAndIsDeletedFalse(domain).isPresent()) {
            throw new BusinessException("LIBRARY_DOMAIN_EXISTS", domain + " is already in the library", HttpStatus.CONFLICT);
        }
        VendorLibraryEntry e = VendorLibraryEntry.builder()
                .name(name).domain(domain).website(website != null ? url(website) : "https://" + domain)
                .status("DRAFT").source("PLATFORM").build();
        apply(e, body);
        repository.save(e);
        return view(e, true, Set.of());
    }

    @Transactional
    public Map<String, Object> update(Long id, Map<String, Object> body) {
        permissionGate.requirePlatform();
        VendorLibraryEntry e = load(id);
        String name = text(body.get("name"));
        if (name != null) e.setName(name);
        String website = text(body.get("website"));
        if (website != null) {
            String domain = domainOf(website);
            if (domain != null && !domain.equals(e.getDomain())) {
                repository.findByDomainAndIsDeletedFalse(domain).filter(o -> !o.getId().equals(e.getId())).ifPresent(o -> {
                    throw new BusinessException("LIBRARY_DOMAIN_EXISTS", domain + " is already in the library", HttpStatus.CONFLICT);
                });
                e.setDomain(domain);
            }
            e.setWebsite(url(website));
        }
        apply(e, body);
        e.setReviewedAt(LocalDateTime.now());
        e.setReviewedBy(utilityService.getLoggedInDataContext().getId());
        repository.save(e);
        return view(e, true, Set.of());
    }

    @Transactional
    public Map<String, Object> changeStatus(Long id, String status) {
        permissionGate.requirePlatform();
        String s = upper(status);
        if (s == null || !STATUSES.contains(s)) throw bad("LIBRARY_STATUS_INVALID", "Status must be DRAFT, PUBLISHED or RETIRED");
        VendorLibraryEntry e = load(id);
        e.setStatus(s);
        if ("PUBLISHED".equals(s)) {
            e.setPublishedAt(LocalDateTime.now());
            e.setReviewedAt(LocalDateTime.now());
            e.setReviewedBy(utilityService.getLoggedInDataContext().getId());
        }
        repository.save(e);
        return view(e, true, Set.of());
    }

    /** Link the entry to the KashiGuard organisation that is this vendor; null or 0 unlinks. */
    @Transactional
    public Map<String, Object> setNetworkTenant(Long id, Long tenantId) {
        permissionGate.requirePlatform();
        VendorLibraryEntry e = load(id);
        if (tenantId == null || tenantId <= 0) e.setNetworkTenantId(null);
        else {
            tenantRepository.findById(tenantId).orElseThrow(() -> new ResourceNotFoundException("Tenant", tenantId));
            e.setNetworkTenantId(tenantId);
        }
        repository.save(e);
        return view(e, true, Set.of());
    }

    /** Organisations that publish a trust centre — candidates for the network link. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> networkCandidates(String search) {
        permissionGate.requirePlatform();
        String q = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> out = new ArrayList<>();
        for (TrustCenter tc : trustCenterRepository.findAll()) {
            if (tc.isDeleted() || !tc.isPublished()) continue;
            String tenantName = tenantRepository.findById(tc.getTenantId()).map(t -> t.getName()).orElse(null);
            String hay = ((tenantName == null ? "" : tenantName) + " " + tc.getTitle() + " " + tc.getSlug()).toLowerCase(Locale.ROOT);
            if (!q.isEmpty() && !hay.contains(q)) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tenantId", tc.getTenantId());
            m.put("tenantName", tenantName);
            m.put("trustCenterTitle", tc.getTitle());
            m.put("trustUrl", trustUrl(tc));
            out.add(m);
            if (out.size() >= 25) break;
        }
        return out;
    }

    // ── onboarding ────────────────────────────────────────────────────────

    /**
     * Ties a vendor being onboarded (or imported) to the library and copies
     * the entry's public facts into fields the organisation left blank.
     *
     * The chosen entry when one was picked (it must be published); otherwise
     * the entry with the same website domain; otherwise — when there is a
     * website — a new DRAFT entry with only the name and domain, for the
     * platform to review. Never throws for a vendor without a website.
     */
    // No @Transactional of its own: it runs inside the caller's (onboarding,
    // or one import row), and a proxy here would mark that transaction
    // rollback-only on any exception even when the import catches it.
    public void linkOnOnboarding(Vendor v, Long chosenEntryId) {
        VendorLibraryEntry e = null;
        if (chosenEntryId != null) {
            e = repository.findByIdAndIsDeletedFalse(chosenEntryId)
                    .filter(x -> "PUBLISHED".equals(x.getStatus()))
                    .orElseThrow(() -> bad("LIBRARY_ENTRY_UNAVAILABLE", "That library vendor is not available"));
        } else {
            String domain = domainOf(v.getWebsite());
            if (domain == null) return;
            e = repository.findByDomainAndIsDeletedFalse(domain).orElse(null);
            if (e != null && "RETIRED".equals(e.getStatus())) return;
            if (e == null) {
                e = VendorLibraryEntry.builder()
                        .name(v.getName()).domain(domain).website("https://" + domain)
                        .status("DRAFT").source("ONBOARDING").build();
                repository.save(e);
                log.info("[VENDOR-LIBRARY] draft entry {} created from onboarding", domain);
            }
        }
        v.setLibraryEntryId(e.getId());
        if (!"PUBLISHED".equals(e.getStatus())) return;          // drafts are not trusted yet: link only
        if (blank(v.getLegalName()))   v.setLegalName(e.getLegalName());
        if (blank(v.getCategory()))    v.setCategory(e.getCategory());
        if (blank(v.getIndustry()))    v.setIndustry(e.getIndustry());
        if (blank(v.getWebsite()))     v.setWebsite(e.getWebsite());
        if (blank(v.getCountry()))     v.setCountry(e.getHeadquartersCountry());
        if (blank(v.getTrustCenterUrl())) {
            String network = kashiGuardTrustUrl(e);
            v.setTrustCenterUrl(network != null ? network : e.getTrustCenterUrl());
        }
    }

    /** {onKashiGuard, kashiGuardTrustUrl} for a vendor row. */
    public Map<String, Object> networkFor(Long entryId) {
        if (entryId == null) return Map.of();
        return repository.findByIdAndIsDeletedFalse(entryId).map(e -> {
            String url = kashiGuardTrustUrl(e);
            Map<String, Object> m = new HashMap<>();
            m.put("onKashiGuard", url != null);
            if (url != null) m.put("kashiGuardTrustUrl", url);
            return m;
        }).orElse(Map.of());
    }

    // ── shared ────────────────────────────────────────────────────────────

    public VendorLibraryEntry load(Long id) {
        return repository.findByIdAndIsDeletedFalse(id)
                .orElseThrow(() -> new ResourceNotFoundException("VendorLibraryEntry", id));
    }

    /** The registrable host of a URL: lower case, no scheme, no "www.", no port or path. */
    public static String domainOf(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        if (!s.matches("(?i)^[a-z][a-z0-9+.-]*://.*")) s = "https://" + s;
        try {
            String host = URI.create(s).getHost();
            if (host == null) return null;
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("www.")) host = host.substring(4);
            return host.contains(".") ? host : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    String kashiGuardTrustUrl(VendorLibraryEntry e) {
        if (e.getNetworkTenantId() == null) return null;
        return trustCenterRepository.findByTenantIdAndIsDeletedFalse(e.getNetworkTenantId())
                .filter(TrustCenter::isPublished)
                .map(this::trustUrl).orElse(null);
    }

    private String trustUrl(TrustCenter tc) {
        String base = appBaseUrl.endsWith("/") ? appBaseUrl.substring(0, appBaseUrl.length() - 1) : appBaseUrl;
        return base + "/trust/" + tc.getSlug();
    }

    private Map<String, Object> view(VendorLibraryEntry e, boolean platform, Set<Long> mine) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("name", e.getName());
        m.put("domain", e.getDomain());
        m.put("legalName", e.getLegalName());
        m.put("category", e.getCategory());
        m.put("industry", e.getIndustry());
        m.put("headquartersCountry", e.getHeadquartersCountry());
        m.put("country", e.getHeadquartersCountry());              // onboarding form prefill
        m.put("description", e.getDescription());
        m.put("website", e.getWebsite());
        m.put("trustCenterUrl", e.getTrustCenterUrl());
        m.put("securityPageUrl", e.getSecurityPageUrl());
        m.put("privacyPolicyUrl", e.getPrivacyPolicyUrl());
        m.put("dpaUrl", e.getDpaUrl());
        m.put("subprocessorsUrl", e.getSubprocessorsUrl());
        m.put("certifications", e.getCertifications());
        m.put("certificationList", splitCsv(e.getCertifications()));
        m.put("typicalDataAccess", e.getTypicalDataAccess());
        m.put("dataAccessLevel", e.getTypicalDataAccess());        // onboarding form prefill
        m.put("status", e.getStatus());
        String network = kashiGuardTrustUrl(e);
        m.put("onKashiGuard", network != null);
        m.put("kashiGuardTrustUrl", network);
        m.put("networkLabel", network != null ? "On KashiGuard" : null);
        m.put("publishedAt", e.getPublishedAt());
        m.put("reviewedAt", e.getReviewedAt());
        m.put("createdAt", e.getCreatedAt());
        if (platform) {
            m.put("source", e.getSource());
            m.put("networkTenantId", e.getNetworkTenantId());
            m.put("networkTenantName", e.getNetworkTenantId() == null ? null
                    : tenantRepository.findById(e.getNetworkTenantId()).map(t -> t.getName()).orElse(null));
            m.put("usedByOrganisations", repository.tenantCounts(List.of(e.getId())).getOrDefault(e.getId(), 0L));
            m.put("enrichmentStatus", e.getEnrichmentStatus());
            m.put("enrichmentError", e.getEnrichmentError());
            m.put("proposedAt", e.getProposedAt());
            try {
                m.put("proposal", e.getProposalJson() == null ? null : mapper.readTree(e.getProposalJson()));
            } catch (Exception ex) {
                m.put("proposal", null);
            }
        } else {
            boolean added = mine.contains(e.getId());
            m.put("inYourVendors", added);
            m.put("inYourVendorsLabel", added ? "Added" : null);
        }
        return m;
    }

    /** Editable public facts — the same for create and update. */
    void apply(VendorLibraryEntry e, Map<String, Object> body) {
        set(body, "legalName", e::setLegalName);
        setUpper(body, "category", e::setCategory);
        set(body, "industry", e::setIndustry);            // option values are "Technology", not codes
        set(body, "headquartersCountry", e::setHeadquartersCountry);
        if (body.containsKey("country") && !body.containsKey("headquartersCountry")) set(body, "country", e::setHeadquartersCountry);
        set(body, "description", e::setDescription);
        setUrl(body, "trustCenterUrl", e::setTrustCenterUrl);
        setUrl(body, "securityPageUrl", e::setSecurityPageUrl);
        setUrl(body, "privacyPolicyUrl", e::setPrivacyPolicyUrl);
        setUrl(body, "dpaUrl", e::setDpaUrl);
        setUrl(body, "subprocessorsUrl", e::setSubprocessorsUrl);
        Object certs = body.get("certifications");
        if (certs != null) e.setCertifications(certifications(certs));
        String access = upper(text(body.get("typicalDataAccess")));
        if (access != null) {
            if (!DATA_ACCESS.contains(access)) throw bad("LIBRARY_DATA_ACCESS_INVALID", "Typical data access must be one of " + DATA_ACCESS);
            e.setTypicalDataAccess(access);
        }
    }

    /** Known codes only, de-duplicated, in a stable order. Accepts a list or "A, B". */
    static String certifications(Object raw) {
        List<String> in = new ArrayList<>();
        if (raw instanceof Collection<?> c) for (Object o : c) in.add(String.valueOf(o));
        else in.addAll(Arrays.asList(String.valueOf(raw).split("[,;]")));
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : in) {
            String code = s.trim().toUpperCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
            if (code.equals("SOC2")) code = "SOC2_TYPE2";
            if (CERTIFICATIONS.contains(code)) out.add(code);
        }
        List<String> ordered = new ArrayList<>(out);
        ordered.sort(Comparator.comparingInt(CERTIFICATIONS::indexOf));
        return ordered.isEmpty() ? null : String.join(",", ordered);
    }

    private boolean readerIsPlatform() {
        if (permissionGate.isPlatform()) return true;
        User me = utilityService.getLoggedInDataContext();
        if (me.getVendorId() != null) {
            throw new BusinessException("FORBIDDEN", "The Vendor Library is for organisations", HttpStatus.FORBIDDEN);
        }
        return false;
    }

    private static List<String> splitCsv(String s) {
        if (s == null || s.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String p : s.split(",")) if (!p.isBlank()) out.add(p.trim());
        return out;
    }

    private static void set(Map<String, Object> body, String key, java.util.function.Consumer<String> setter) {
        if (!body.containsKey(key)) return;
        String v = text(body.get(key));
        setter.accept(v);
    }

    private static void setUpper(Map<String, Object> body, String key, java.util.function.Consumer<String> setter) {
        if (!body.containsKey(key)) return;
        String v = upper(text(body.get(key)));
        setter.accept(v == null ? null : v.replace(' ', '_'));
    }

    private static void setUrl(Map<String, Object> body, String key, java.util.function.Consumer<String> setter) {
        if (!body.containsKey(key)) return;
        String v = text(body.get(key));
        setter.accept(v == null ? null : url(v));
    }

    static String url(String s) {
        String u = s.trim().matches("(?i)^https?://.*") ? s.trim() : "https://" + s.trim();
        if (u.length() > 500 || !u.matches("(?i)^https?://[^\\s/$.?#][^\\s]*$")) throw bad("LIBRARY_URL_INVALID", s + " is not a web address");
        return u;
    }

    private static String text(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }

    private static String upper(String s) {
        return s == null || s.isBlank() ? null : s.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private static BusinessException bad(String code, String msg) {
        return new BusinessException(code, msg, HttpStatus.BAD_REQUEST);
    }
}
