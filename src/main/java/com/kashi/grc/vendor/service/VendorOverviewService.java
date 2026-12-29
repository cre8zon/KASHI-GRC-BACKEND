package com.kashi.grc.vendor.service;

import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.common.time.TimeZoneService;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.domain.VendorCertificate;
import com.kashi.grc.vendor.repository.VendorCertificateRepository;
import com.kashi.grc.vendor.repository.VendorRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * The vendor programme at a glance: how far reviews have got for each risk
 * level, what is overdue, which vendors still need a DPA or an owner, and
 * which certificates are about to lapse.
 *
 * One read of the organisation's vendors and its certificates; everything
 * else is counted in memory. An organisation has hundreds of vendors, not
 * millions, and this keeps the numbers consistent with each other — they all
 * come from the same snapshot.
 */
@Service
@RequiredArgsConstructor
public class VendorOverviewService {

    static final List<String> RISK_ORDER = List.of("CRITICAL", "HIGH", "MEDIUM", "LOW", "UNRATED");
    private static final int EXPIRY_WINDOW_DAYS = 60;

    private final VendorRepository            vendorRepository;
    private final VendorCertificateRepository certificateRepository;
    private final VendorReassessmentService   reassessmentService;
    private final UtilityService              utilityService;
    private final TimeZoneService             zones;
    private final com.kashi.grc.vendor.monitoring.repository.VendorMonitoringSignalRepository signalRepository;
    private final com.kashi.grc.vendor.discovery.repository.VendorDiscoveryItemRepository    discoveryRepository;

    @Transactional(readOnly = true)
    public Map<String, Object> overview() {
        if (utilityService.getLoggedInDataContext().getVendorId() != null) {
            // A vendor's own users sit in the organisation's tenant; this is the
            // organisation's view of all its vendors, not theirs.
            throw new com.kashi.grc.common.exception.BusinessException("FORBIDDEN",
                    "Only the organisation can see its vendor programme",
                    org.springframework.http.HttpStatus.FORBIDDEN);
        }
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        LocalDate today = LocalDate.now(zones.forTenant(tenantId));

        List<Vendor> all = vendorRepository.findAllForTenant(tenantId);
        List<Vendor> live = all.stream().filter(v -> !"TERMINATED".equals(v.getStatus())).toList();

        Set<Long> openWork = vendorRepository.vendorIdsWithOpenWork(tenantId);
        Map<Long, LocalDateTime> lastDone = vendorRepository.lastCompletedAssessmentByVendor(tenantId);

        // Overdue re-assessments, from the same calculation the reminders use.
        Set<Long> overdue = new HashSet<>();
        int dueSoon = 0;
        Map<String, Object> due = reassessmentService.dueList(30);
        for (Object o : (List<?>) due.getOrDefault("due", List.of())) {
            if (!(o instanceof Map<?, ?> m)) continue;
            if ("OVERDUE".equals(m.get("status"))) overdue.add(((Number) m.get("vendorId")).longValue());
            else dueSoon++;
        }

        // ── review progress by risk ──────────────────────────────────────
        Map<String, int[]> byRisk = new LinkedHashMap<>();       // notReviewed, inProgress, reviewed, overdue
        for (String r : RISK_ORDER) byRisk.put(r, new int[4]);
        for (Vendor v : live) {
            String risk = v.getRiskClassification() == null ? "UNRATED" : v.getRiskClassification().toUpperCase(Locale.ROOT);
            int[] row = byRisk.computeIfAbsent(risk, k -> new int[4]);
            if (openWork.contains(v.getId()))       row[1]++;
            else if (overdue.contains(v.getId()))   row[3]++;
            else if (lastDone.containsKey(v.getId())) row[2]++;
            else                                    row[0]++;
        }
        List<Map<String, Object>> reviewByRisk = new ArrayList<>();
        byRisk.forEach((risk, c) -> {
            if (c[0] + c[1] + c[2] + c[3] == 0) return;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("risk", risk);
            m.put("notReviewed", c[0]);
            m.put("inProgress", c[1]);
            m.put("reviewed", c[2]);
            m.put("overdue", c[3]);
            m.put("total", c[0] + c[1] + c[2] + c[3]);
            reviewByRisk.add(m);
        });

        // ── categories, status, owners, DPA ─────────────────────────────
        Map<String, Integer> byCategory = new TreeMap<>();
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        int noOwner = 0, dpaNeeded = 0, dpaSigned = 0;
        for (Vendor v : all) byStatus.merge(v.getStatus() == null ? "UNKNOWN" : v.getStatus(), 1, Integer::sum);
        for (Vendor v : live) {
            byCategory.merge(v.getCategory() == null ? "UNCATEGORISED" : v.getCategory(), 1, Integer::sum);
            if (v.getBusinessOwnerId() == null || v.getSecurityOwnerId() == null) noOwner++;
            if (v.getDpaStatus() != null && VendorDpa.OUTSTANDING.contains(v.getDpaStatus())) dpaNeeded++;
            if ("SIGNED".equals(v.getDpaStatus())) dpaSigned++;
        }
        List<Map<String, Object>> categories = new ArrayList<>();
        byCategory.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> categories.add(Map.of("category", e.getKey(), "count", e.getValue())));

        // ── certificates ────────────────────────────────────────────────
        Set<Long> liveIds = new HashSet<>();
        for (Vendor v : live) liveIds.add(v.getId());
        int expired = 0, expiring = 0;
        Map<String, LocalDate> latest = new HashMap<>();          // vendorId:type → latest expiry
        for (VendorCertificate c : certificateRepository.findByTenantIdAndIsDeletedFalse(tenantId)) {
            if (!liveIds.contains(c.getVendorId()) || c.getExpiresOn() == null) continue;
            latest.merge(c.getVendorId() + ":" + c.getCertificateType(), c.getExpiresOn(),
                    (a, b) -> a.isAfter(b) ? a : b);
        }
        for (LocalDate exp : latest.values()) {
            if (exp.isBefore(today)) expired++;
            else if (!exp.isAfter(today.plusDays(EXPIRY_WINDOW_DAYS))) expiring++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("today", today);
        out.put("total", live.size());
        out.put("archived", all.size() - live.size());
        out.put("byStatus", byStatus);
        out.put("reviewByRisk", reviewByRisk);
        out.put("byCategory", categories);
        out.put("reviewsInProgress", live.stream().filter(v -> openWork.contains(v.getId())).count());
        out.put("reassessmentOverdue", overdue.size());
        out.put("reassessmentDueIn30Days", dueSoon);
        out.put("neverAssessed", ((List<?>) due.getOrDefault("notStarted", List.of())).size());
        out.put("dpaNeeded", dpaNeeded);
        out.put("dpaSigned", dpaSigned);
        out.put("withoutOwner", noOwner);
        out.put("certificatesExpired", expired);
        out.put("certificatesExpiringSoon", expiring);
        out.put("certificateWindowDays", EXPIRY_WINDOW_DAYS);

        // ── monitoring and discovery ────────────────────────────────────
        int alerts = 0, highAlerts = 0;
        for (var sig : signalRepository.findByTenantIdAndStatus(tenantId, "NEW")) {
            if (!liveIds.contains(sig.getVendorId())) continue;
            alerts++;
            if ("HIGH".equals(sig.getSeverity()) || "CRITICAL".equals(sig.getSeverity())) highAlerts++;
        }
        out.put("monitoringOpen", alerts);
        out.put("monitoringHigh", highAlerts);
        int discNew = 0, discAi = 0;
        for (var d : discoveryRepository.findByTenantId(tenantId)) {
            if (!"NEW".equals(d.getStatus())) continue;
            discNew++;
            if (d.isAiTool()) discAi++;
        }
        out.put("discoveredNew", discNew);
        out.put("discoveredNewAi", discAi);
        return out;
    }
}
