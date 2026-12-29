package com.kashi.grc.vendor.discovery.service;

import com.kashi.grc.common.config.multitenancy.TenantContext;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.time.TimeZoneService;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.integration.service.ThirdPartyAppDiscovery;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.vendor.discovery.domain.VendorDiscoveryItem;
import com.kashi.grc.vendor.discovery.repository.VendorDiscoveryItemRepository;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.library.domain.VendorLibraryEntry;
import com.kashi.grc.vendor.library.repository.VendorLibraryEntryRepository;
import com.kashi.grc.vendor.library.service.VendorLibraryService;
import com.kashi.grc.vendor.repository.VendorRepository;
import com.kashi.grc.vendor.service.VendorProfileService;
import com.kashi.grc.vendor.service.VendorRiskService;
import com.opencsv.CSVReader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Vendor discovery: third-party apps in use at the organisation, set against
 * its vendor register, so the ones nobody reviewed (shadow IT, shadow AI)
 * surface.
 *
 * Sources: the Google Workspace and Microsoft connectors (read-only, see
 * ThirdPartyAppDiscovery), nightly and on demand; and an uploaded list (an
 * expense export, an SSO app list) for anything the connectors do not see.
 *
 * Nothing is onboarded automatically. An app whose domain or name matches an
 * existing vendor is marked LINKED; everything else waits as NEW for someone
 * with vendor.lifecycle to add, link or ignore it.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VendorDiscoveryService {

    private static final String[] MANAGE = {"vendor.lifecycle"};
    private static final Set<String> STATUSES = Set.of("NEW", "ONBOARDED", "LINKED", "IGNORED");

    /** Names and domains that mark an app as an AI service. */
    private static final List<String> AI_MARKERS = List.of(
            "openai", "chatgpt", "gpt", "anthropic", "claude", "gemini", "bard", "copilot", "perplexity",
            "midjourney", "jasper", "otter.ai", "otter ai", "fireflies", "grammarly", "huggingface", "hugging face",
            "cohere", "mistral", "character.ai", "poe.com", "writesonic", "copy.ai", "descript", "synthesia",
            "elevenlabs", "runwayml", "tldv", "tl;dv", "read.ai", "notta", "krisp", "deepl", "quillbot",
            "gamma.app", "tome.app", "beautiful.ai", "replit", "cursor", "tabnine", "codeium", "phind",
            "you.com", "pi.ai", "deepseek", "groq", "lovable", "bolt.new", "v0.dev", " ai", "ai ");

    private final VendorDiscoveryItemRepository repository;
    private final ThirdPartyAppDiscovery        discovery;
    private final VendorRepository              vendorRepository;
    private final VendorLibraryEntryRepository  libraryRepository;
    private final VendorLibraryService          libraryService;
    private final VendorProfileService          profileService;
    private final VendorRiskService             riskService;
    private final PermissionGate                permissionGate;
    private final UtilityService                utilityService;
    private final TimeZoneService               zones;
    private final PlatformTransactionManager    txManager;

    /** tenantId → the last scan's outcome, for the panel. */
    private final Map<Long, Map<String, Object>> lastScan = new ConcurrentHashMap<>();
    private final Set<Long> running = ConcurrentHashMap.newKeySet();

    // ── reading ───────────────────────────────────────────────────────────

    public Map<String, Object> list(String status) {
        Long tenantId = organisationTenant();
        String s = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
        List<VendorDiscoveryItem> all = repository.findByTenantId(tenantId);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String st : List.of("NEW", "ONBOARDED", "LINKED", "IGNORED")) counts.put(st, 0);
        int newAi = 0;
        for (VendorDiscoveryItem i : all) {
            counts.merge(i.getStatus(), 1, Integer::sum);
            if ("NEW".equals(i.getStatus()) && i.isAiTool()) newAi++;
        }
        Map<Long, String> vendorNames = new HashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        all.stream()
                .filter(i -> s == null || s.equals(i.getStatus()))
                .sorted(Comparator.comparing((VendorDiscoveryItem i) -> !"NEW".equals(i.getStatus()))
                        .thenComparing(i -> !i.isAllUsers())
                        .thenComparing(i -> -(i.getUserCount() == null ? 0 : i.getUserCount()))
                        .thenComparing(i -> i.getName().toLowerCase(Locale.ROOT)))
                .forEach(i -> items.add(view(i, vendorNames)));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("counts", counts);
        out.put("newAiTools", newAi);
        out.put("connectedSources", discovery.connectedSources(tenantId));
        out.put("scanning", running.contains(tenantId));
        out.put("lastScan", lastScan.get(tenantId));
        return out;
    }

    // ── scanning ──────────────────────────────────────────────────────────

    /** Scan the connectors now, in the background. */
    public Map<String, Object> scanNow() {
        Long tenantId = organisationTenant();
        permissionGate.require(MANAGE);
        if (discovery.connectedSources(tenantId).isEmpty()) {
            throw new BusinessException("DISCOVERY_NO_CONNECTOR",
                    "Connect Google Workspace or Microsoft under Integrations first, or upload a list of apps.",
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }
        if (!running.add(tenantId)) return Map.of("started", false, "reason", "a scan is already running");
        SecurityContext security = SecurityContextHolder.getContext();
        Long tenantCtx = TenantContext.getCurrentTenant();
        Thread t = new Thread(() -> {
            SecurityContextHolder.setContext(security);
            if (tenantCtx != null) TenantContext.setCurrentTenant(tenantCtx);
            try {
                scanTenant(tenantId, "manual");
            } finally {
                running.remove(tenantId);
                SecurityContextHolder.clearContext();
                TenantContext.clear();
                UtilityService.clearRequestCache();
            }
        }, "vendor-discovery-" + tenantId);
        t.setDaemon(true);
        t.start();
        return Map.of("started", true);
    }

    /** Nightly, at 03:00 in each organisation's time zone, for organisations with a connector. */
    @Scheduled(cron = "0 35 * * * *")
    public void nightly() {
        for (TimeZoneService.LocalHour h : zones.tenantsAtHour(3)) {
            Long tenantId = h.tenantId();
            if (discovery.connectedSources(tenantId).isEmpty() || !running.add(tenantId)) continue;
            try {
                TenantContext.setCurrentTenant(tenantId);
                scanTenant(tenantId, "nightly");
            } catch (Exception e) {
                log.warn("[DISCOVERY] nightly tenant={} failed: {}", tenantId, e.getMessage());
            } finally {
                running.remove(tenantId);
                TenantContext.clear();
                UtilityService.clearRequestCache();
            }
        }
    }

    void scanTenant(Long tenantId, String trigger) {
        ThirdPartyAppDiscovery.Result r = discovery.discover(tenantId);
        int[] counts = upsert(tenantId, r.apps());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", LocalDateTime.now());
        m.put("trigger", trigger);
        m.put("sources", r.sourcesRead());
        m.put("errors", r.errors());
        m.put("found", r.apps().size());
        m.put("new", counts[0]);
        lastScan.put(tenantId, m);
        log.info("[DISCOVERY] tenant={} | {} | apps={} | new={} | errors={}", tenantId, trigger, r.apps().size(), counts[0], r.errors().size());
    }

    /** Upload: CSV with columns name, domain (or website/url), users. Same matching as the connectors. */
    public Map<String, Object> upload(MultipartFile file) {
        Long tenantId = organisationTenant();
        permissionGate.require(MANAGE);
        if (file == null || file.isEmpty()) throw new BusinessException("DISCOVERY_FILE_EMPTY", "Choose a CSV file.");
        if (file.getSize() > 2L * 1024 * 1024) throw new BusinessException("DISCOVERY_FILE_TOO_LARGE", "The file is larger than 2 MB.");
        List<ThirdPartyAppDiscovery.DiscoveredApp> apps = new ArrayList<>();
        try (CSVReader reader = new CSVReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
            String[] header = reader.readNext();
            if (header == null) throw new BusinessException("DISCOVERY_FILE_EMPTY", "The file has no rows.");
            int nameCol = -1, domainCol = -1, usersCol = -1;
            for (int c = 0; c < header.length; c++) {
                String h = header[c].replace("\uFEFF", "").trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
                if (nameCol < 0 && List.of("name", "app", "application", "appname", "vendor", "merchant").contains(h)) nameCol = c;
                else if (domainCol < 0 && List.of("domain", "website", "url", "site").contains(h)) domainCol = c;
                else if (usersCol < 0 && List.of("users", "usercount", "seats", "count").contains(h)) usersCol = c;
            }
            if (nameCol < 0) throw new BusinessException("DISCOVERY_FILE_COLUMNS", "The file needs a 'name' column (domain and users are optional).");
            String[] row;
            int n = 0;
            while ((row = reader.readNext()) != null && n < 2000) {
                if (row.length <= nameCol || row[nameCol].isBlank()) continue;
                String name = row[nameCol].trim();
                String domain = domainCol >= 0 && row.length > domainCol ? VendorLibraryService.domainOf(row[domainCol]) : null;
                int users = 0;
                if (usersCol >= 0 && row.length > usersCol) {
                    try { users = Integer.parseInt(row[usersCol].trim()); } catch (NumberFormatException ignored) { }
                }
                apps.add(new ThirdPartyAppDiscovery.DiscoveredApp("UPLOAD",
                        (domain != null ? domain : name.toLowerCase(Locale.ROOT)), name, domain, users, Set.of(), null));
                n++;
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("DISCOVERY_FILE_UNREADABLE", "The file could not be read as CSV.");
        }
        int[] counts = upsert(tenantId, apps);
        return Map.of("rows", apps.size(), "new", counts[0]);
    }

    /** {new items, updated items} */
    private int[] upsert(Long tenantId, List<ThirdPartyAppDiscovery.DiscoveredApp> apps) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        int[] counts = new int[2];
        tx.executeWithoutResult(s -> {
            List<Vendor> vendors = vendorRepository.findAllForTenant(tenantId);
            LocalDateTime now = LocalDateTime.now();
            for (ThirdPartyAppDiscovery.DiscoveredApp a : apps) {
                if (a.externalId() == null || a.externalId().isBlank()) continue;
                String extId = a.externalId().length() > 255 ? a.externalId().substring(0, 255) : a.externalId();
                VendorDiscoveryItem i = repository.findByTenantIdAndSourceAndExternalId(tenantId, a.source(), extId).orElse(null);
                boolean isNew = i == null;
                if (isNew) {
                    i = VendorDiscoveryItem.builder().tenantId(tenantId).source(a.source()).externalId(extId)
                            .name(cut(a.name(), 255)).firstSeenAt(now).status("NEW").build();
                }
                i.setLastSeenAt(now);
                if (a.domain() != null) i.setDomain(a.domain());
                if (a.publisher() != null) i.setPublisher(cut(a.publisher(), 255));
                if (a.userCount() > 0 || isNew) i.setUserCount(a.userCount());
                if (!"UPLOAD".equals(a.source())) i.setAllUsers(a.allUsers());
                if (!a.scopes().isEmpty()) i.setScopes(String.join(" ", a.scopes()));

                VendorLibraryEntry lib = library(i);
                if (lib != null) {
                    i.setLibraryEntryId(lib.getId());
                    if (i.getDomain() == null) i.setDomain(lib.getDomain());
                }
                i.setAiTool(looksLikeAi(i, lib));

                if ("NEW".equals(i.getStatus())) {
                    Vendor match = matchVendor(i, vendors);
                    if (match != null) {
                        i.setStatus("LINKED");
                        i.setVendorId(match.getId());
                    }
                }
                repository.save(i);
                counts[isNew ? 0 : 1]++;
            }
        });
        return counts;
    }

    // ── decisions ─────────────────────────────────────────────────────────

    /** Register the app as a vendor (no assessment, nothing sent) and mark it ONBOARDED. */
    public Map<String, Object> addAsVendor(Long itemId) {
        Long tenantId = organisationTenant();
        permissionGate.require(MANAGE);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return tx.execute(s -> {
            VendorDiscoveryItem i = repository.findByIdAndTenantId(itemId, tenantId)
                    .orElseThrow(() -> new ResourceNotFoundException("VendorDiscoveryItem", itemId));
            if (i.getVendorId() != null) {
                throw new BusinessException("DISCOVERY_ALREADY_VENDOR", "This app is already linked to a vendor.", HttpStatus.CONFLICT);
            }
            VendorLibraryEntry lib = i.getLibraryEntryId() == null ? null
                    : libraryRepository.findByIdAndIsDeletedFalse(i.getLibraryEntryId()).orElse(null);
            String name = lib != null && "PUBLISHED".equals(lib.getStatus()) ? lib.getName() : i.getName();
            if (vendorRepository.lowerCaseNames(tenantId).contains(name.toLowerCase(Locale.ROOT))) {
                throw new BusinessException("DISCOVERY_NAME_TAKEN",
                        "A vendor called \"" + name + "\" already exists — link the app to it instead.", HttpStatus.CONFLICT);
            }
            Vendor v = Vendor.builder()
                    .tenantId(tenantId)
                    .name(name)
                    .website(i.getDomain() != null ? "https://" + i.getDomain() : null)
                    .category(i.isAiTool() ? "AI_SERVICE" : null)
                    .status("ACTIVE")
                    .build();
            libraryService.linkOnOnboarding(v, lib != null && "PUBLISHED".equals(lib.getStatus()) ? lib.getId() : null);
            profileService.applyDefaults(v);
            v.setCurrentRiskScore(riskService.calculate(tenantId, v.getDataAccessLevel(), v.getRiskClassification(),
                    v.getCriticality(), v.getIndustry(), null));
            vendorRepository.save(v);
            decide(i, "ONBOARDED", v.getId());
            repository.save(i);
            log.info("[DISCOVERY] app {} registered as vendor {} | tenant={}", i.getName(), v.getId(), tenantId);
            return Map.of("vendorId", v.getId(), "name", v.getName());
        });
    }

    /** IGNORED, back to NEW, or LINKED to an existing vendor of the organisation. */
    public Map<String, Object> decide(Long itemId, String status, Long vendorId) {
        Long tenantId = organisationTenant();
        permissionGate.require(MANAGE);
        String st = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("NEW", "IGNORED", "LINKED").contains(st)) {
            throw new BusinessException("DISCOVERY_STATUS_INVALID", "Status must be NEW, IGNORED or LINKED", HttpStatus.BAD_REQUEST);
        }
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return tx.execute(s -> {
            VendorDiscoveryItem i = repository.findByIdAndTenantId(itemId, tenantId)
                    .orElseThrow(() -> new ResourceNotFoundException("VendorDiscoveryItem", itemId));
            Long link = null;
            if ("LINKED".equals(st)) {
                if (vendorId == null) throw new BusinessException("DISCOVERY_VENDOR_REQUIRED", "Choose the vendor to link to", HttpStatus.BAD_REQUEST);
                link = vendorRepository.findByIdAndTenantIdAndIsDeletedFalse(vendorId, tenantId)
                        .orElseThrow(() -> new ResourceNotFoundException("Vendor", vendorId)).getId();
            }
            decide(i, st, link);
            repository.save(i);
            return view(i, new HashMap<>());
        });
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private void decide(VendorDiscoveryItem i, String status, Long vendorId) {
        i.setStatus(status);
        i.setVendorId(vendorId);
        i.setDecidedBy(utilityService.getLoggedInDataContext().getId());
        i.setDecidedAt(LocalDateTime.now());
    }

    private VendorLibraryEntry library(VendorDiscoveryItem i) {
        if (i.getDomain() != null) {
            Optional<VendorLibraryEntry> byDomain = libraryRepository.findByDomainAndIsDeletedFalse(i.getDomain());
            if (byDomain.isPresent()) return byDomain.get();
        }
        return null;
    }

    private static Vendor matchVendor(VendorDiscoveryItem i, List<Vendor> vendors) {
        String name = norm(i.getName());
        for (Vendor v : vendors) {
            if ("TERMINATED".equals(v.getStatus())) continue;
            String d = VendorLibraryService.domainOf(v.getWebsite());
            if (i.getDomain() != null && d != null && (d.equals(i.getDomain()) || i.getDomain().endsWith("." + d))) return v;
            if (i.getLibraryEntryId() != null && i.getLibraryEntryId().equals(v.getLibraryEntryId())) return v;
            if (!name.isEmpty() && name.equals(norm(v.getName()))) return v;
        }
        return null;
    }

    private static boolean looksLikeAi(VendorDiscoveryItem i, VendorLibraryEntry lib) {
        if (lib != null && "AI_SERVICE".equals(lib.getCategory())) return true;
        String hay = " " + (i.getName() + " " + (i.getDomain() == null ? "" : i.getDomain())
                + " " + (i.getPublisher() == null ? "" : i.getPublisher())).toLowerCase(Locale.ROOT) + " ";
        for (String m : AI_MARKERS) if (hay.contains(m)) return true;
        return i.getDomain() != null && i.getDomain().endsWith(".ai");
    }

    private Map<String, Object> view(VendorDiscoveryItem i, Map<Long, String> vendorNames) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", i.getId());
        m.put("source", i.getSource());
        m.put("name", i.getName());
        m.put("domain", i.getDomain());
        m.put("publisher", i.getPublisher());
        m.put("userCount", i.getUserCount());
        m.put("allUsers", i.isAllUsers());
        m.put("scopeCount", i.getScopes() == null || i.getScopes().isBlank() ? 0 : i.getScopes().split(" ").length);
        m.put("scopes", i.getScopes());
        m.put("aiTool", i.isAiTool());
        m.put("status", i.getStatus());
        m.put("vendorId", i.getVendorId());
        if (i.getVendorId() != null) {
            m.put("vendorName", vendorNames.computeIfAbsent(i.getVendorId(),
                    id -> vendorRepository.findById(id).map(Vendor::getName).orElse(null)));
        }
        m.put("libraryEntryId", i.getLibraryEntryId());
        m.put("firstSeenAt", i.getFirstSeenAt());
        m.put("lastSeenAt", i.getLastSeenAt());
        return m;
    }

    private Long organisationTenant() {
        User me = utilityService.getLoggedInDataContext();
        if (me.getVendorId() != null) {
            throw new BusinessException("FORBIDDEN", "Vendor discovery is the organisation's view", HttpStatus.FORBIDDEN);
        }
        return me.getTenantId();
    }

    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\b(inc|ltd|llc|pvt|private|limited|corp|corporation|gmbh)\\b", "")
                .replaceAll("[^a-z0-9]", "");
    }

    private static String cut(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }
}
