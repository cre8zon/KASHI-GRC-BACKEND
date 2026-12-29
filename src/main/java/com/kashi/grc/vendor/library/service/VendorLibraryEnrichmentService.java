package com.kashi.grc.vendor.library.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kashi.grc.ai.chat.AiChatService;
import com.kashi.grc.ai.domain.AiEnums.TaskType;
import com.kashi.grc.ai.guardrail.PromptInjectionScanner;
import com.kashi.grc.common.config.multitenancy.TenantContext;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.vendor.library.domain.VendorLibraryEntry;
import com.kashi.grc.vendor.library.repository.VendorLibraryEntryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.*;

/**
 * AI enrichment of a Vendor Library entry from the vendor's own public pages.
 *
 * Reads the home page, the pages it links to about trust, security, privacy,
 * DPAs and sub-processors, and the usual addresses for them (trust.domain,
 * /security, /trust, /privacy, /subprocessors). The model proposes values;
 * nothing is written to the entry until a platform admin applies them, field
 * by field.
 *
 * What the model says is checked before it is even shown:
 *  - a link is kept only if it is a page we actually read or a link found on
 *    one — it cannot invent an address;
 *  - a certification is kept only if the page it cites contains its name
 *    ("SOC 2", "27001", …) — it cannot invent a certificate;
 *  - category and data access must be one of the known codes.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VendorLibraryEnrichmentService {

    private static final String PROMPT = "vendor.library.enrich";
    private static final int MAX_PAGES = 8;
    private static final int PAGE_CHARS = 5000;

    static final List<String> CATEGORIES = List.of(
            "CLOUD_INFRASTRUCTURE", "SAAS_APPLICATION", "PAYMENTS_FINANCIAL", "DATA_ANALYTICS", "AI_SERVICE",
            "COMMUNICATION", "SECURITY", "HR_PAYROLL", "MARKETING_SALES", "CUSTOMER_SUPPORT", "DEVELOPER_TOOLS",
            "PROFESSIONAL_SERVICES", "OUTSOURCED_OPERATIONS", "HARDWARE_FACILITIES", "LOGISTICS", "OTHER");
    static final List<String> DATA_ACCESS = List.of("NONE", "PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");

    /** Words a page must contain for a certification claim to stand. */
    private static final Map<String, List<String>> CERT_EVIDENCE = Map.ofEntries(
            Map.entry("SOC2_TYPE2", List.of("soc 2", "soc2", "soc ii")),
            Map.entry("SOC2_TYPE1", List.of("soc 2", "soc2", "soc ii")),
            Map.entry("ISO27001", List.of("27001")),
            Map.entry("ISO27701", List.of("27701")),
            Map.entry("ISO27017", List.of("27017")),
            Map.entry("ISO27018", List.of("27018")),
            Map.entry("ISO22301", List.of("22301")),
            Map.entry("PCI_DSS", List.of("pci")),
            Map.entry("HIPAA", List.of("hipaa")),
            Map.entry("CSA_STAR", List.of("star", "csa")),
            Map.entry("FEDRAMP", List.of("fedramp")),
            Map.entry("C5", List.of("c5")),
            Map.entry("TISAX", List.of("tisax")),
            Map.entry("CERT_IN_EMPANELLED", List.of("cert-in", "cert in")));

    private static final List<String> TOPIC_WORDS = List.of(
            "trust", "security", "privacy", "dpa", "data processing", "data-processing", "subprocessor",
            "sub-processor", "compliance", "certification", "gdpr", "legal");

    private static final List<String> URL_FIELDS = List.of(
            "trustCenterUrl", "securityPageUrl", "privacyPolicyUrl", "dpaUrl", "subprocessorsUrl");
    static final List<String> APPLICABLE = List.of(
            "legalName", "description", "headquartersCountry", "category", "typicalDataAccess", "certifications",
            "trustCenterUrl", "securityPageUrl", "privacyPolicyUrl", "dpaUrl", "subprocessorsUrl");

    private final VendorLibraryEntryRepository repository;
    private final VendorLibraryService         libraryService;
    private final PublicPageFetcher            fetcher;
    private final AiChatService                chatService;
    private final PromptInjectionScanner       injectionScanner;
    private final PermissionGate               permissionGate;
    private final UtilityService               utilityService;
    private final ObjectMapper                 mapper;
    private final PlatformTransactionManager   txManager;

    /** Starts the enrichment in the background; the entry's enrichmentStatus tracks it. */
    public Map<String, Object> start(Long entryId) {
        permissionGate.requirePlatform();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        VendorLibraryEntry e = libraryService.load(entryId);
        if ("RUNNING".equals(e.getEnrichmentStatus()) && e.getProposedAt() != null
                && e.getProposedAt().isAfter(LocalDateTime.now().minusMinutes(10))) {
            return Map.of("started", false, "reason", "already running");
        }
        tx.executeWithoutResult(s -> {
            VendorLibraryEntry x = libraryService.load(entryId);
            x.setEnrichmentStatus("RUNNING");
            x.setEnrichmentError(null);
            x.setProposedAt(LocalDateTime.now());
            repository.save(x);
        });

        Long userId = utilityService.getLoggedInDataContext().getId();
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        SecurityContext security = SecurityContextHolder.getContext();
        Long tenantCtx = TenantContext.getCurrentTenant();
        Thread t = new Thread(() -> {
            SecurityContextHolder.setContext(security);
            if (tenantCtx != null) TenantContext.setCurrentTenant(tenantCtx);
            try {
                run(entryId, tenantId, userId, tx);
            } finally {
                SecurityContextHolder.clearContext();
                TenantContext.clear();
                UtilityService.clearRequestCache();
            }
        }, "vendor-library-enrich-" + entryId);
        t.setDaemon(true);
        t.start();
        return Map.of("started", true);
    }

    /** Copies the chosen proposed fields onto the entry and clears the proposal. */
    public Map<String, Object> apply(Long entryId, List<String> fields) {
        permissionGate.requirePlatform();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return tx.execute(s -> {
            VendorLibraryEntry e = libraryService.load(entryId);
            if (e.getProposalJson() == null) {
                throw new BusinessException("LIBRARY_NO_PROPOSAL", "There is nothing to apply", HttpStatus.BAD_REQUEST);
            }
            JsonNode proposal;
            try { proposal = mapper.readTree(e.getProposalJson()).path("fields"); }
            catch (Exception ex) { throw new BusinessException("LIBRARY_NO_PROPOSAL", "The proposal could not be read", HttpStatus.BAD_REQUEST); }
            Map<String, Object> body = new HashMap<>();
            for (String f : fields == null ? APPLICABLE : fields) {
                if (!APPLICABLE.contains(f)) continue;
                JsonNode v = proposal.path(f).path("value");
                if (v.isMissingNode() || v.isNull()) continue;
                if (v.isArray()) {
                    List<String> list = new ArrayList<>();
                    v.forEach(n -> list.add(n.asText()));
                    body.put(f, list);
                } else body.put(f, v.asText());
            }
            libraryService.apply(e, body);
            e.setProposalJson(null);
            e.setEnrichmentStatus("IDLE");
            e.setReviewedAt(LocalDateTime.now());
            e.setReviewedBy(utilityService.getLoggedInDataContext().getId());
            repository.save(e);
            return Map.of("applied", body.keySet());
        });
    }

    public void discard(Long entryId) {
        permissionGate.requirePlatform();
        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            VendorLibraryEntry e = libraryService.load(entryId);
            e.setProposalJson(null);
            e.setEnrichmentStatus("IDLE");
            e.setEnrichmentError(null);
            repository.save(e);
        });
    }

    // ── the run ───────────────────────────────────────────────────────────

    private void run(Long entryId, Long tenantId, Long userId, TransactionTemplate tx) {
        try {
            VendorLibraryEntry e = tx.execute(s -> libraryService.load(entryId));
            String domain = e.getDomain();
            String home = e.getWebsite() != null ? e.getWebsite() : "https://" + domain;

            Map<String, PublicPageFetcher.Page> pages = new LinkedHashMap<>();
            Set<String> knownLinks = new LinkedHashSet<>();
            PublicPageFetcher.Page homePage = fetcher.fetch(home).orElse(null);
            if (homePage != null) {
                pages.put(homePage.url(), homePage);
                homePage.links().forEach(l -> knownLinks.add(l.url()));
            }

            // Links on the home page about trust, security, privacy — on the vendor's own domain or a trust host.
            List<String> queue = new ArrayList<>();
            if (homePage != null) {
                for (PublicPageFetcher.Link l : homePage.links()) {
                    String hay = (l.url() + " " + l.label()).toLowerCase(Locale.ROOT);
                    if (TOPIC_WORDS.stream().anyMatch(hay::contains) && related(l.url(), domain)) queue.add(l.url());
                }
            }
            for (String guess : List.of("https://trust." + domain, "https://" + domain + "/trust",
                    "https://" + domain + "/security", "https://" + domain + "/privacy",
                    "https://" + domain + "/legal/dpa", "https://" + domain + "/subprocessors")) {
                queue.add(guess);
            }
            for (String u : queue) {
                if (pages.size() >= MAX_PAGES) break;
                String norm = u.replaceAll("/+$", "");
                if (pages.keySet().stream().anyMatch(k -> k.replaceAll("/+$", "").equals(norm))) continue;
                fetcher.fetch(u).ifPresent(p -> {
                    pages.put(p.url(), p);
                    p.links().forEach(l -> knownLinks.add(l.url()));
                });
            }
            if (pages.isEmpty()) {
                fail(tx, entryId, "Could not read " + home + " — the site may block automated visits.");
                return;
            }

            StringBuilder sb = new StringBuilder();
            for (PublicPageFetcher.Page p : pages.values()) {
                String text = p.text().length() > PAGE_CHARS ? p.text().substring(0, PAGE_CHARS) : p.text();
                sb.append("=== PAGE ").append(p.url()).append(p.title() != null ? " — " + p.title() : "").append('\n')
                  .append(text).append("\n\n");
            }
            List<String> linkList = knownLinks.stream()
                    .filter(l -> TOPIC_WORDS.stream().anyMatch(w -> l.toLowerCase(Locale.ROOT).contains(w.replace(" ", ""))))
                    .limit(60).toList();

            AiChatService.AiResult res = chatService.completeJson(
                    AiChatService.AiCall.of(PROMPT, TaskType.VENDOR_REPORT_SUMMARY)
                            .tenant(tenantId).user(userId)
                            .entity("VENDOR_LIBRARY", entryId)
                            .pipeline("vendor.library.enrich")
                            .var("vendorName", e.getName())
                            .var("domain", domain)
                            .var("categories", String.join(", ", CATEGORIES))
                            .var("dataAccess", String.join(", ", DATA_ACCESS))
                            .var("certifications", String.join(", ", VendorLibraryService.CERTIFICATIONS))
                            .var("links", String.join("\n", linkList))
                            .var("pages", injectionScanner.wrapUntrusted("vendor-website",
                                    injectionScanner.scan(sb.toString()).sanitised())));
            JsonNode out = res.json();
            if (out == null) { fail(tx, entryId, "The AI returned no answer"); return; }

            ObjectNode proposal = mapper.createObjectNode();
            ObjectNode fields = proposal.putObject("fields");
            Set<String> readUrls = pages.keySet();
            Set<String> allowedUrls = new HashSet<>(readUrls);
            allowedUrls.addAll(knownLinks);

            putText(fields, "legalName", out.path("legalName"), 255);
            putText(fields, "description", out.path("description"), 1200);
            putText(fields, "headquartersCountry", out.path("headquartersCountry"), 100);
            putCode(fields, "category", out.path("category"), CATEGORIES);
            putCode(fields, "typicalDataAccess", out.path("typicalDataAccess"), DATA_ACCESS);
            for (String f : URL_FIELDS) {
                String u = out.path(f).asText("").trim();
                if (!u.isEmpty() && matchesAny(u, allowedUrls)) {
                    ObjectNode n = fields.putObject(f);
                    n.put("value", u);
                    n.put("source", u);
                }
            }
            ArrayNode certs = mapper.createArrayNode();
            ArrayNode certSources = mapper.createArrayNode();
            Set<String> seenCodes = new HashSet<>();
            for (JsonNode c : out.path("certifications")) {
                String code = c.path("code").asText("").toUpperCase(Locale.ROOT);
                String src = c.path("evidenceUrl").asText("");
                if (!CERT_EVIDENCE.containsKey(code)) continue;
                PublicPageFetcher.Page p = pageFor(src, pages);
                if (p == null) continue;
                String body = p.text().toLowerCase(Locale.ROOT);
                if (CERT_EVIDENCE.get(code).stream().noneMatch(body::contains)) continue;
                if (!seenCodes.add(code)) continue;
                certs.add(code);
                certSources.add(p.url());
            }
            if (!certs.isEmpty()) {
                ObjectNode n = fields.putObject("certifications");
                n.set("value", certs);
                n.set("sources", certSources);
            }
            ArrayNode read = proposal.putArray("pagesRead");
            readUrls.forEach(read::add);
            proposal.put("ranAt", LocalDateTime.now().toString());
            if (out.hasNonNull("notes")) proposal.put("notes", cut(out.path("notes").asText(), 500));

            String json = mapper.writeValueAsString(proposal);
            tx.executeWithoutResult(s -> {
                VendorLibraryEntry x = libraryService.load(entryId);
                x.setProposalJson(json);
                x.setEnrichmentStatus("READY");
                x.setEnrichmentError(null);
                x.setProposedAt(LocalDateTime.now());
                repository.save(x);
            });
            log.info("[VENDOR-LIBRARY] enrichment ready | entry={} | pages={} | fields={}", entryId, pages.size(), fields.size());
        } catch (Exception ex) {
            log.warn("[VENDOR-LIBRARY] enrichment failed | entry={} | {}", entryId, ex.toString());
            fail(tx, entryId, "Enrichment failed: " + cut(ex.getMessage() == null ? ex.toString() : ex.getMessage(), 300));
        }
    }

    private void fail(TransactionTemplate tx, Long entryId, String why) {
        try {
            tx.executeWithoutResult(s -> {
                VendorLibraryEntry x = libraryService.load(entryId);
                x.setEnrichmentStatus("FAILED");
                x.setEnrichmentError(cut(why, 500));
                repository.save(x);
            });
        } catch (Exception ignored) { }
    }

    // ── checks ────────────────────────────────────────────────────────────

    /** Same registrable domain (or a subdomain), or a host that is plainly a trust portal. */
    private static boolean related(String url, String domain) {
        try {
            String host = URI.create(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals(domain) || host.endsWith("." + domain) || host.startsWith("trust.") || host.contains("trust");
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean matchesAny(String url, Set<String> allowed) {
        String n = url.replaceAll("/+$", "");
        for (String a : allowed) if (a.replaceAll("/+$", "").equalsIgnoreCase(n)) return true;
        return false;
    }

    private static PublicPageFetcher.Page pageFor(String url, Map<String, PublicPageFetcher.Page> pages) {
        if (url == null || url.isBlank()) return null;
        String n = url.replaceAll("/+$", "");
        for (Map.Entry<String, PublicPageFetcher.Page> e : pages.entrySet()) {
            if (e.getKey().replaceAll("/+$", "").equalsIgnoreCase(n)) return e.getValue();
        }
        return null;
    }

    private static void putText(ObjectNode fields, String key, JsonNode v, int max) {
        String s = v.asText("").trim();
        if (s.isEmpty() || s.equalsIgnoreCase("null") || s.equalsIgnoreCase("unknown")) return;
        fields.putObject(key).put("value", cut(s, max));
    }

    private static void putCode(ObjectNode fields, String key, JsonNode v, List<String> allowed) {
        String s = v.asText("").trim().toUpperCase(Locale.ROOT);
        if (allowed.contains(s)) fields.putObject(key).put("value", s);
    }

    private static String cut(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }
}
