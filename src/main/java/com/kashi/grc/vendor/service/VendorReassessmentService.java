package com.kashi.grc.vendor.service;

import com.kashi.grc.common.repository.DbRepository;
import com.kashi.grc.common.security.AccountAccessService;
import com.kashi.grc.common.time.TimeZoneService;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.notification.service.NotificationService;
import com.kashi.grc.usermanagement.domain.RoleSide;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.domain.VendorTier;
import com.kashi.grc.vendor.repository.VendorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * When each vendor is due to be assessed again, and the reminders for it.
 *
 * ── THE RULE ──────────────────────────────────────────────────────────────
 *   due date = the day the vendor's last completed assessment finished
 *              + its tier's re-assessment frequency (months)
 *
 * Dates are the organisation's own (its time zone), so "due today" is today
 * where the vendor managers are. A vendor with assessment work under way is
 * not due — it is being done. A vendor whose tier has no frequency is never
 * due. Suspended and terminated vendors are left alone.
 *
 * ── REMINDERS, NOT AUTOMATIC STARTS ───────────────────────────────────────
 * Nothing goes to a vendor without a person deciding. Every morning at 08:00
 * in each organisation's time zone, the people who manage vendors (holders of
 * vendor.lifecycle) are told about vendors due in 30 days, due today, and —
 * once a week — still overdue. The due list (GET /v1/vendors/reassessments)
 * has a one-click start, which goes through VendorAssessmentStartService.
 *
 * The same list also carries vendors that were registered but never assessed
 * (bulk import), so they don't get forgotten.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VendorReassessmentService {

    public static final String PERM_MANAGE = "vendor.lifecycle";
    private static final int REMIND_BEFORE_DAYS = 30;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy");

    private final VendorRepository     vendorRepository;
    private final VendorTierResolver   tierResolver;
    private final TimeZoneService      zones;
    private final UtilityService       utilityService;
    private final DbRepository         dbRepository;
    private final NotificationService  notificationService;
    private final AccountAccessService accountAccess;

    /** The caller's organisation: due and overdue within {@code withinDays}, plus never-assessed vendors. */
    @Transactional(readOnly = true)
    public Map<String, Object> dueList(int withinDays) {
        if (utilityService.getLoggedInDataContext().getVendorId() != null) {
            // A vendor's own users sit in the organisation's tenant; this is the
            // organisation's view of all its vendors, not theirs.
            throw new com.kashi.grc.common.exception.BusinessException("FORBIDDEN",
                    "Only the organisation can see its vendor programme",
                    org.springframework.http.HttpStatus.FORBIDDEN);
        }
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        ZoneId zone = zones.forTenant(tenantId);
        LocalDate today = LocalDate.now(zone);
        int window = Math.max(0, Math.min(withinDays, 365));

        List<Map<String, Object>> due = new ArrayList<>();
        List<Map<String, Object>> notStarted = new ArrayList<>();
        Set<Long> withContact = vendorRepository.vendorIdsWithUsers(tenantId);
        for (Item i : compute(tenantId, zone, today)) {
            if (i.lastAssessedOn == null) {
                notStarted.add(i.view(withContact.contains(i.vendor.getId()), today));
            } else if (i.dueOn != null && !i.dueOn.isAfter(today.plusDays(window))) {
                due.add(i.view(withContact.contains(i.vendor.getId()), today));
            }
        }
        due.sort(Comparator.comparing(m -> (LocalDate) m.get("dueOn")));
        notStarted.sort(Comparator.comparing(m -> String.valueOf(m.get("name")).toLowerCase()));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("today", today);
        out.put("withinDays", window);
        out.put("due", due);
        out.put("notStarted", notStarted);
        return out;
    }

    // ── reminders ─────────────────────────────────────────────────────────

    /** Hourly, acting on the organisations where it is 08:00. */
    @Scheduled(cron = "0 20 * * * *")
    public void remind() {
        for (TimeZoneService.LocalHour h : zones.tenantsAtHour(8)) {
            try {
                if (!accountAccess.tenantOperating(h.tenantId())) continue;
                remindTenant(h.tenantId(), h.zone(), h.today());
            } catch (Exception e) {
                log.error("[VENDOR-REASSESS] reminder run failed | tenant={} | {}", h.tenantId(), e.getMessage());
            }
        }
    }

    // No class-level transaction: the notifications write, and each read is its own.
    public void remindTenant(Long tenantId, ZoneId zone, LocalDate today) {
        List<Long> managers = null;
        int sent = 0;
        for (Item i : compute(tenantId, zone, today)) {
            if (i.lastAssessedOn == null || i.dueOn == null) continue;
            long days = ChronoUnit.DAYS.between(today, i.dueOn);
            String type, message;
            if (days == REMIND_BEFORE_DAYS) {
                type = "VENDOR_REASSESSMENT_DUE";
                message = i.vendor.getName() + " is due for re-assessment on " + DAY.format(i.dueOn) + " (in 30 days).";
            } else if (days == 0) {
                type = "VENDOR_REASSESSMENT_DUE";
                message = i.vendor.getName() + " is due for re-assessment today.";
            } else if (days < 0 && (-days) % 7 == 0) {
                type = "VENDOR_REASSESSMENT_OVERDUE";
                message = i.vendor.getName() + "'s re-assessment is " + (-days) + " days overdue (was due "
                        + DAY.format(i.dueOn) + ").";
            } else {
                continue;
            }
            if (managers == null) {
                managers = dbRepository.findUserIdsByPermissionAndTenant(PERM_MANAGE, tenantId, RoleSide.ORGANIZATION.name())
                        .stream().filter(u -> accountAccess.userOperating(u, tenantId)).toList();
                if (managers.isEmpty()) {
                    log.warn("[VENDOR-REASSESS] no one holds {} in tenant {} — reminders not sent", PERM_MANAGE, tenantId);
                    return;
                }
            }
            notificationService.sendToUsers(managers, type, message, "VENDOR", i.vendor.getId());
            sent++;
        }
        if (sent > 0) log.info("[VENDOR-REASSESS] tenant={} | reminders={}", tenantId, sent);
    }

    // ── the calculation ───────────────────────────────────────────────────

    private final class Item {
        final Vendor vendor;
        final VendorTier tier;
        final LocalDate lastAssessedOn;
        final LocalDate dueOn;

        Item(Vendor vendor, VendorTier tier, LocalDate lastAssessedOn, LocalDate dueOn) {
            this.vendor = vendor; this.tier = tier; this.lastAssessedOn = lastAssessedOn; this.dueOn = dueOn;
        }

        Map<String, Object> view(boolean hasContact, LocalDate today) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("vendorId", vendor.getId());
            m.put("name", vendor.getName());
            m.put("riskScore", vendor.getCurrentRiskScore());
            m.put("criticality", vendor.getCriticality());
            m.put("tierName", tier != null ? tier.getTierName() : null);
            m.put("frequencyMonths", tier != null ? tier.getAssessmentFrequencyMonths() : null);
            m.put("lastAssessedOn", lastAssessedOn);
            m.put("dueOn", dueOn);
            m.put("daysUntilDue", dueOn == null ? null : ChronoUnit.DAYS.between(today, dueOn));
            m.put("status", lastAssessedOn == null ? "NOT_STARTED"
                    : dueOn.isBefore(today) ? "OVERDUE" : dueOn.isEqual(today) ? "DUE_TODAY" : "DUE_SOON");
            m.put("hasContact", hasContact);
            m.put("contactEmail", vendor.getPrimaryContactEmail());
            return m;
        }
    }

    /** Every active vendor of the organisation without work under way, with its due date where it has one. */
    private List<Item> compute(Long tenantId, ZoneId zone, LocalDate today) {
        List<Vendor> vendors = vendorRepository.findActiveForTenant(tenantId);
        if (vendors.isEmpty()) return List.of();
        Map<Long, LocalDateTime> last = vendorRepository.lastCompletedAssessmentByVendor(tenantId);
        Set<Long> busy = vendorRepository.vendorIdsWithOpenWork(tenantId);

        List<Item> out = new ArrayList<>();
        for (Vendor v : vendors) {
            if (busy.contains(v.getId())) continue;
            VendorTier tier = tierResolver.tierOf(v).orElse(null);
            LocalDateTime finished = last.get(v.getId());
            if (finished == null) {
                out.add(new Item(v, tier, null, null));
                continue;
            }
            Integer months = tier != null ? tier.getAssessmentFrequencyMonths() : null;
            if (months == null || months <= 0) continue;              // no schedule for this tier
            LocalDate lastOn = TimeZoneService.inZone(finished, zone).toLocalDate();
            out.add(new Item(v, tier, lastOn, lastOn.plusMonths(months)));
        }
        return out;
    }
}
