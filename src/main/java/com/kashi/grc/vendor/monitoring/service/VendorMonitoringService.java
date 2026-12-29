package com.kashi.grc.vendor.monitoring.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.kashi.grc.common.config.multitenancy.TenantContext;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.common.repository.DbRepository;
import com.kashi.grc.common.security.AccountAccessService;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.time.TimeZoneService;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.notification.service.NotificationService;
import com.kashi.grc.usermanagement.domain.RoleSide;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.library.service.VendorLibraryService;
import com.kashi.grc.vendor.monitoring.domain.VendorMonitoringSignal;
import com.kashi.grc.vendor.monitoring.repository.VendorMonitoringSignalRepository;
import com.kashi.grc.vendor.repository.VendorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Continuous monitoring of an organisation's vendors from free public
 * sources (see MonitoringFeeds). Daily at 06:00 in the organisation's time
 * zone, and on demand.
 *
 * Signals are information, not verdicts: each one is acknowledged or
 * dismissed by a person. A HIGH or CRITICAL signal notifies the vendor's
 * security and business owners — or, when it has none, everyone holding
 * vendor.lifecycle.
 *
 * Matching is deliberately conservative, because a false alarm about a
 * supplier costs trust:
 *  - breaches: the breached site's domain is the vendor's website domain (or
 *    a subdomain of it); only breaches added to the catalogue in the last two
 *    years; spam lists and fabricated breaches ignored;
 *  - exploited vulnerabilities: CISA's vendorProject equals the vendor's name
 *    or the first word(s) of it, or the label of its website domain; only
 *    entries added in the last 30 days.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VendorMonitoringService {

    private static final String[] MANAGE = {"vendor.lifecycle"};
    private static final int BREACH_WINDOW_DAYS = 730;
    private static final int KEV_WINDOW_DAYS = 30;

    private final VendorMonitoringSignalRepository repository;
    private final VendorRepository                 vendorRepository;
    private final MonitoringFeeds                  feeds;
    private final NotificationService              notificationService;
    private final DbRepository                     dbRepository;
    private final AccountAccessService             accountAccess;
    private final PermissionGate                   permissionGate;
    private final UtilityService                   utilityService;
    private final TimeZoneService                  zones;
    private final PlatformTransactionManager       txManager;
    private final com.kashi.grc.vendor.monitoring.repository.VendorRatingsConfigRepository  ratingsConfigRepository;
    private final com.kashi.grc.vendor.monitoring.repository.VendorSecurityRatingRepository ratingRepository;
    private final RatingsProviderClient            ratingsClient;
    private final VendorRatingsService             ratingsService;

    private final Set<Long> running = ConcurrentHashMap.newKeySet();
    private final Map<Long, Map<String, Object>> lastRun = new ConcurrentHashMap<>();

    // ── reading ───────────────────────────────────────────────────────────

    public Map<String, Object> forVendor(Long vendorId) {
        Long tenantId = organisationTenant();
        vendorRepository.findByIdAndTenantIdAndIsDeletedFalse(vendorId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("Vendor", vendorId));
        List<Map<String, Object>> items = new ArrayList<>();
        for (VendorMonitoringSignal s : repository.findByTenantIdAndVendorIdOrderByLastSeenAtDesc(tenantId, vendorId)) {
            items.add(view(s, null));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("lastRun", lastRun.get(tenantId));
        out.put("running", running.contains(tenantId));
        List<String> sources = new ArrayList<>(List.of("Have I Been Pwned", "CISA Known Exploited Vulnerabilities", "TLS certificate", "security.txt"));
        ratingsConfigRepository.findByTenantId(tenantId).filter(c -> c.isEnabled())
                .ifPresent(c -> sources.add(VendorRatingsService.label(c.getProvider())));
        out.put("sources", sources);
        out.put("rating", ratingsService.latest(tenantId, vendorId));
        return out;
    }

    /** Open (NEW) signals across the organisation, newest first. */
    public List<Map<String, Object>> open() {
        Long tenantId = organisationTenant();
        Map<Long, String> names = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        repository.findByTenantIdAndStatus(tenantId, "NEW").stream()
                .sorted(Comparator.comparing(VendorMonitoringSignal::getLastSeenAt).reversed())
                .forEach(s -> out.add(view(s, names.computeIfAbsent(s.getVendorId(),
                        id -> vendorRepository.findById(id).map(Vendor::getName).orElse(null)))));
        return out;
    }

    public Map<String, Object> decide(Long signalId, String status, String note) {
        Long tenantId = organisationTenant();
        permissionGate.require(MANAGE);
        String st = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("NEW", "ACKNOWLEDGED", "DISMISSED").contains(st)) {
            throw new BusinessException("SIGNAL_STATUS_INVALID", "Status must be NEW, ACKNOWLEDGED or DISMISSED", HttpStatus.BAD_REQUEST);
        }
        return new TransactionTemplate(txManager).execute(tx -> {
            VendorMonitoringSignal s = repository.findByIdAndTenantId(signalId, tenantId)
                    .orElseThrow(() -> new ResourceNotFoundException("VendorMonitoringSignal", signalId));
            s.setStatus(st);
            s.setDecidedBy(utilityService.getLoggedInDataContext().getId());
            s.setDecidedAt(LocalDateTime.now());
            if (note != null && !note.isBlank()) s.setNote(note.length() > 1000 ? note.substring(0, 1000) : note.trim());
            repository.save(s);
            return view(s, null);
        });
    }

    // ── running ───────────────────────────────────────────────────────────

    public Map<String, Object> runNow() {
        Long tenantId = organisationTenant();
        permissionGate.require(MANAGE);
        if (!running.add(tenantId)) return Map.of("started", false, "reason", "a check is already running");
        SecurityContext security = SecurityContextHolder.getContext();
        Long tenantCtx = TenantContext.getCurrentTenant();
        Thread t = new Thread(() -> {
            SecurityContextHolder.setContext(security);
            if (tenantCtx != null) TenantContext.setCurrentTenant(tenantCtx);
            try {
                runTenant(tenantId, "manual");
            } catch (Exception e) {
                log.warn("[MONITORING] manual run tenant={} failed: {}", tenantId, e.toString());
            } finally {
                running.remove(tenantId);
                SecurityContextHolder.clearContext();
                TenantContext.clear();
                UtilityService.clearRequestCache();
            }
        }, "vendor-monitoring-" + tenantId);
        t.setDaemon(true);
        t.start();
        return Map.of("started", true);
    }

    @Scheduled(cron = "0 50 * * * *")
    public void daily() {
        for (TimeZoneService.LocalHour h : zones.tenantsAtHour(6)) {
            Long tenantId = h.tenantId();
            try {
                if (!accountAccess.tenantOperating(tenantId) || !running.add(tenantId)) continue;
                try {
                    TenantContext.setCurrentTenant(tenantId);
                    runTenant(tenantId, "daily");
                } finally {
                    running.remove(tenantId);
                    TenantContext.clear();
                    UtilityService.clearRequestCache();
                }
            } catch (Exception e) {
                log.warn("[MONITORING] daily tenant={} failed: {}", tenantId, e.toString());
            }
        }
    }

    void runTenant(Long tenantId, String trigger) {
        LocalDate today = LocalDate.now(zones.forTenant(tenantId));
        JsonNode breaches = feeds.breaches();
        JsonNode kev = feeds.kev();
        List<Vendor> vendors = vendorRepository.findAllForTenant(tenantId).stream()
                .filter(v -> !"TERMINATED".equals(v.getStatus())).toList();

        List<VendorMonitoringSignal> fresh = new ArrayList<>();
        int checked = 0, rated = 0;
        // The organisation's own ratings subscription, if it has one switched on.
        var ratings = ratingsConfigRepository.findByTenantId(tenantId).filter(c -> c.isEnabled()).orElse(null);
        String ratingsError = null;
        for (Vendor v : vendors) {
            String domain = VendorLibraryService.domainOf(v.getWebsite());
            List<VendorMonitoringSignal> found = new ArrayList<>();
            if (domain != null && breaches != null) found.addAll(breachSignals(v, domain, breaches, today));
            if (kev != null) found.addAll(kevSignals(v, domain, kev.path("vulnerabilities"), today));
            if (domain != null) {
                feeds.certificateExpiry(domain).ifPresent(exp -> tlsSignal(v, domain, exp, today).ifPresent(found::add));
                feeds.securityTxtExpiry(domain).ifPresent(exp -> {
                    if (exp.isBefore(today)) found.add(signal(v, "SECURITY_TXT", "LOW",
                            v.getName() + "'s security.txt expired on " + exp,
                            "The vendor's vulnerability-disclosure contact file (/.well-known/security.txt) is past its Expires date, so its security contact may be out of date.",
                            "security.txt", "https://" + domain + "/.well-known/security.txt", exp, "sectxt:" + exp));
                });
            }
            if (ratings != null && ratingsError == null && domain != null) {
                try {
                    if (rated > 0) Thread.sleep(400);          // stay well inside the provider's rate limit
                    Optional<VendorMonitoringSignal> rs = ratingSignal(tenantId, v, domain, ratings, today);
                    rated++;
                    rs.ifPresent(found::add);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    ratingsError = "stopped";
                } catch (RatingsProviderClient.KeyRejectedException e) {
                    // A refused key fails every vendor the same way: stop asking, report it once.
                    ratingsError = VendorRatingsService.label(ratings.getProvider()) + ": " + e.getMessage();
                    log.warn("[MONITORING] tenant={} ratings stopped: {}", tenantId, ratingsError);
                }
            }
            fresh.addAll(save(tenantId, v.getId(), found));
            checked++;
        }
        notify(tenantId, fresh);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", LocalDateTime.now());
        m.put("trigger", trigger);
        m.put("vendors", checked);
        m.put("newSignals", fresh.size());
        m.put("breachFeed", breaches != null);
        m.put("kevFeed", kev != null);
        if (ratings != null) {
            m.put("ratingsProvider", VendorRatingsService.label(ratings.getProvider()));
            m.put("vendorsRated", rated);
            if (ratingsError != null) m.put("ratingsError", ratingsError);
        }
        lastRun.put(tenantId, m);
        log.info("[MONITORING] tenant={} | {} | vendors={} | new signals={}", tenantId, trigger, checked, fresh.size());
    }

    // ── the checks ────────────────────────────────────────────────────────

    private List<VendorMonitoringSignal> breachSignals(Vendor v, String domain, JsonNode breaches, LocalDate today) {
        List<VendorMonitoringSignal> out = new ArrayList<>();
        for (JsonNode b : breaches) {
            String d = b.path("Domain").asText("").toLowerCase(Locale.ROOT);
            if (d.startsWith("www.")) d = d.substring(4);
            if (d.isEmpty() || !(d.equals(domain) || d.endsWith("." + domain))) continue;
            if (b.path("IsSpamList").asBoolean(false) || b.path("IsFabricated").asBoolean(false)) continue;
            LocalDate added = date(b.path("AddedDate").asText(null));
            if (added == null || added.isBefore(today.minusDays(BREACH_WINDOW_DAYS))) continue;
            List<String> classes = new ArrayList<>();
            b.path("DataClasses").forEach(c -> classes.add(c.asText()));
            boolean serious = classes.stream().anyMatch(c -> c.toLowerCase(Locale.ROOT).contains("password"))
                    || b.path("IsSensitive").asBoolean(false);
            String name = b.path("Name").asText();
            out.add(signal(v, "BREACH", serious ? "HIGH" : "MEDIUM",
                    b.path("Title").asText(name) + " breach (" + b.path("BreachDate").asText("date unknown") + ")",
                    String.format("%,d accounts. Data exposed: %s. Ask the vendor whether your data was affected and what they changed.",
                            b.path("PwnCount").asLong(0), String.join(", ", classes)),
                    "Have I Been Pwned", "https://haveibeenpwned.com/PwnedWebsites#" + name, date(b.path("BreachDate").asText(null)),
                    "hibp:" + name));
        }
        return out;
    }

    private List<VendorMonitoringSignal> kevSignals(Vendor v, String domain, JsonNode vulns, LocalDate today) {
        List<VendorMonitoringSignal> out = new ArrayList<>();
        String vName = norm(v.getName());
        String label = domain == null ? null : norm(domain.split("\\.")[0]);
        for (JsonNode k : vulns) {
            LocalDate added = date(k.path("dateAdded").asText(null));
            if (added == null || added.isBefore(today.minusDays(KEV_WINDOW_DAYS))) continue;
            String project = norm(k.path("vendorProject").asText(""));
            if (project.length() < 3) continue;
            boolean match = project.equals(vName) || vName.startsWith(project + " ") || project.equals(label == null ? "" : label);
            if (!match) continue;
            String cve = k.path("cveID").asText();
            boolean ransomware = "known".equalsIgnoreCase(k.path("knownRansomwareCampaignUse").asText(""));
            out.add(signal(v, "EXPLOITED_VULNERABILITY", ransomware ? "CRITICAL" : "HIGH",
                    cve + " — " + k.path("vulnerabilityName").asText(k.path("product").asText("")),
                    k.path("shortDescription").asText("") + " Product: " + k.path("product").asText("") + ". "
                            + "Exploited in the wild" + (ransomware ? ", including by ransomware" : "")
                            + ". Ask the vendor whether the product you use is affected and when it was patched.",
                    "CISA KEV", "https://nvd.nist.gov/vuln/detail/" + cve, added, "kev:" + cve));
        }
        return out;
    }

    private Optional<VendorMonitoringSignal> tlsSignal(Vendor v, String domain, LocalDate expires, LocalDate today) {
        long days = ChronoUnit.DAYS.between(today, expires);
        String severity = days < 0 ? "CRITICAL" : days <= 7 ? "HIGH" : days <= 21 ? "MEDIUM" : null;
        if (severity == null) return Optional.empty();
        return Optional.of(signal(v, "TLS_CERTIFICATE", severity,
                days < 0 ? domain + "'s website certificate expired on " + expires
                         : domain + "'s website certificate expires in " + days + " day" + (days == 1 ? "" : "s"),
                "An expiring certificate on the vendor's own site is a sign of weak operational hygiene; an expired one breaks secure connections to it.",
                "TLS certificate", "https://" + domain, expires, "tls:" + expires));
    }

    /**
     * Reads and stores the vendor's rating, and returns a signal when it fell
     * a grade since the last reading, or is under the organisation's threshold.
     * The threshold signal is keyed by month, so a vendor that stays low is
     * raised again monthly rather than daily.
     */
    private Optional<VendorMonitoringSignal> ratingSignal(Long tenantId, Vendor v, String domain,
                                                          com.kashi.grc.vendor.monitoring.domain.VendorRatingsConfig cfg,
                                                          LocalDate today) {
        Optional<RatingsProviderClient.Rating> got = ratingsClient.rating(cfg.getProvider(), cfg.getApiKey(), domain);
        if (got.isEmpty()) return Optional.empty();
        RatingsProviderClient.Rating r = got.get();
        var previous = ratingRepository.findFirstByTenantIdAndVendorIdOrderByCheckedAtDesc(tenantId, v.getId()).orElse(null);
        new TransactionTemplate(txManager).executeWithoutResult(tx -> ratingRepository.save(
                com.kashi.grc.vendor.monitoring.domain.VendorSecurityRating.builder()
                        .tenantId(tenantId).vendorId(v.getId()).provider(cfg.getProvider())
                        .score(r.score()).grade(r.grade()).scaleMax(r.scaleMax())
                        .domain(domain).profileUrl(r.profileUrl()).checkedAt(LocalDateTime.now()).build()));
        String provider = VendorRatingsService.label(cfg.getProvider());
        String scoreText = r.score().stripTrailingZeros().toPlainString() + "/" + r.scaleMax();

        if (previous != null && previous.getGrade() != null && r.grade() != null
                && cfg.getProvider().equals(previous.getProvider())) {
            int drop = r.grade().charAt(0) - previous.getGrade().charAt(0);     // 'A'→'C' = 2
            if (drop > 0) {
                return Optional.of(signal(v, "RATING_DROP", drop >= 2 || "D".equals(r.grade()) || "F".equals(r.grade()) ? "HIGH" : "MEDIUM",
                        v.getName() + "'s " + provider + " rating fell from " + previous.getGrade() + " to " + r.grade(),
                        "Now " + scoreText + (previous.getScore() == null ? "" : " (was " + previous.getScore().stripTrailingZeros().toPlainString() + ")") + ". "
                                + "Look at what changed in " + provider + " and ask the vendor about it.",
                        provider, r.profileUrl(), today, "rating-drop:" + previous.getGrade() + ">" + r.grade() + ":" + today));
            }
        }
        if (cfg.getAlertBelowScore() != null && r.score().doubleValue() < cfg.getAlertBelowScore()) {
            return Optional.of(signal(v, "RATING_LOW", "MEDIUM",
                    v.getName() + "'s " + provider + " rating is " + r.grade() + " (" + scoreText + ")",
                    "Below your alert threshold of " + cfg.getAlertBelowScore() + ".",
                    provider, r.profileUrl(), today, "rating-low:" + today.getYear() + "-" + today.getMonthValue()));
        }
        return Optional.empty();
    }

    // ── storing and telling people ────────────────────────────────────────

    private List<VendorMonitoringSignal> save(Long tenantId, Long vendorId, List<VendorMonitoringSignal> found) {
        if (found.isEmpty()) return List.of();
        return new TransactionTemplate(txManager).execute(tx -> {
            List<VendorMonitoringSignal> fresh = new ArrayList<>();
            LocalDateTime now = LocalDateTime.now();
            for (VendorMonitoringSignal s : found) {
                Optional<VendorMonitoringSignal> existing =
                        repository.findByTenantIdAndVendorIdAndDedupKey(tenantId, vendorId, s.getDedupKey());
                if (existing.isPresent()) {
                    existing.get().setLastSeenAt(now);
                    repository.save(existing.get());
                } else {
                    s.setTenantId(tenantId);
                    s.setFirstSeenAt(now);
                    s.setLastSeenAt(now);
                    repository.save(s);
                    fresh.add(s);
                }
            }
            return fresh;
        });
    }

    private void notify(Long tenantId, List<VendorMonitoringSignal> fresh) {
        List<Long> managers = null;
        for (VendorMonitoringSignal s : fresh) {
            if (!Set.of("HIGH", "CRITICAL").contains(s.getSeverity())) continue;
            Vendor v = vendorRepository.findById(s.getVendorId()).orElse(null);
            if (v == null) continue;
            List<Long> to = new ArrayList<>();
            if (v.getSecurityOwnerId() != null) to.add(v.getSecurityOwnerId());
            if (v.getBusinessOwnerId() != null && !to.contains(v.getBusinessOwnerId())) to.add(v.getBusinessOwnerId());
            if (to.isEmpty()) {
                if (managers == null) {
                    managers = dbRepository.findUserIdsByPermissionAndTenant(MANAGE[0], tenantId, RoleSide.ORGANIZATION.name())
                            .stream().filter(u -> accountAccess.userOperating(u, tenantId)).toList();
                }
                to = managers;
            }
            if (to.isEmpty()) continue;
            try {
                notificationService.sendToUsers(to, "VENDOR_MONITORING_ALERT",
                        v.getName() + ": " + s.getTitle(), "VENDOR", v.getId());
            } catch (Exception e) {
                log.warn("[MONITORING] notify failed | vendor={} | {}", v.getId(), e.getMessage());
            }
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private static VendorMonitoringSignal signal(Vendor v, String type, String severity, String title, String detail,
                                                 String source, String url, LocalDate occurred, String key) {
        return VendorMonitoringSignal.builder()
                .vendorId(v.getId()).signalType(type).severity(severity)
                .title(title.length() > 300 ? title.substring(0, 300) : title)
                .detail(detail).source(source).sourceUrl(url != null && url.length() > 500 ? url.substring(0, 500) : url)
                .occurredOn(occurred).dedupKey(key.length() > 200 ? key.substring(0, 200) : key)
                .status("NEW").build();
    }

    private Map<String, Object> view(VendorMonitoringSignal s, String vendorName) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("vendorId", s.getVendorId());
        if (vendorName != null) m.put("vendorName", vendorName);
        m.put("type", s.getSignalType());
        m.put("severity", s.getSeverity());
        m.put("title", s.getTitle());
        m.put("detail", s.getDetail());
        m.put("source", s.getSource());
        m.put("sourceUrl", s.getSourceUrl());
        m.put("occurredOn", s.getOccurredOn());
        m.put("status", s.getStatus());
        m.put("note", s.getNote());
        m.put("firstSeenAt", s.getFirstSeenAt());
        m.put("lastSeenAt", s.getLastSeenAt());
        return m;
    }

    private Long organisationTenant() {
        User me = utilityService.getLoggedInDataContext();
        if (me.getVendorId() != null) {
            throw new BusinessException("FORBIDDEN", "Vendor monitoring is the organisation's view", HttpStatus.FORBIDDEN);
        }
        return me.getTenantId();
    }

    private static LocalDate date(String s) {
        if (s == null || s.length() < 10) return null;
        try { return LocalDate.parse(s.substring(0, 10)); } catch (Exception e) { return null; }
    }

    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT)
                .replaceAll("\\b(inc|ltd|llc|pvt|private|limited|corp|corporation|gmbh|technologies|software)\\b", " ")
                .replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
    }
}
