package com.kashi.grc.audit.scheduler;

import com.kashi.grc.audit.domain.AuditControlInstance;
import com.kashi.grc.audit.repository.AuditControlInstanceRepository;
import com.kashi.grc.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * AuditEvidenceReminderScheduler — daily job for evidence due date reminders.
 *
 * Runs at 08:00 every morning.
 * Finds all AuditControlInstance rows where:
 *   - auditeeAssignedUserId IS NOT NULL
 *   - auditeeEvidenceSubmitted = false
 *   - evidenceDueDate IS NOT NULL
 *   - evidenceDueDate <= today + 3 days (approaching or overdue)
 *
 * Sends AUDIT_EVIDENCE_DUE_SOON for approaching and AUDIT_EVIDENCE_OVERDUE
 * for past-due controls.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditEvidenceReminderScheduler {

    private final AuditControlInstanceRepository controlInstanceRepository;
    private final NotificationService            notificationService;
    /** Suspended organisations and people are not reminded — they cannot act. */
    private final com.kashi.grc.common.security.AccountAccessService accountAccess;
    /** Each organisation is reminded at 08:00 in its own time zone. */
    private final com.kashi.grc.common.time.TimeZoneService zones;

    // 08:00 every morning in each ORGANISATION's time zone — it used to be
    // 08:00 on the server's clock (UTC), 13:30 in India. Runs hourly and takes
    // the organisations where it is 8 o'clock, each with its own "today".
    @Scheduled(cron = "0 0 * * * *")
    public void sendEvidenceReminders() {
        java.util.Map<Long, LocalDate> todayOf = new java.util.HashMap<>();
        for (com.kashi.grc.common.time.TimeZoneService.LocalHour h : zones.tenantsAtHour(8)) todayOf.put(h.tenantId(), h.today());
        if (todayOf.isEmpty()) return;
        log.info("[AUDIT-REMINDER] Running evidence due date reminder check | organisations={}", todayOf.size());
        try {
            // Widest window any of them needs; each control is then judged by its own organisation's today.
            LocalDate latest = todayOf.values().stream().max(LocalDate::compareTo).orElse(LocalDate.now());
            List<AuditControlInstance> dueSoon =
                    controlInstanceRepository.findDueForEvidenceReminder(latest.plusDays(3));

            int reminded = 0;
            for (AuditControlInstance ctrl : dueSoon) {
                LocalDate today = todayOf.get(ctrl.getTenantId());
                if (today == null) continue;                                  // not 8 o'clock there
                if (ctrl.getEvidenceDueDate().isAfter(today.plusDays(3))) continue;
                if (!accountAccess.userOperating(ctrl.getAuditeeAssignedUserId(), ctrl.getTenantId())) continue;
                LocalDate due     = ctrl.getEvidenceDueDate();
                boolean   overdue = due.isBefore(today);

                String subject = overdue
                        ? "AUDIT_EVIDENCE_OVERDUE"
                        : "AUDIT_EVIDENCE_DUE_SOON";
                String message = overdue
                        ? "Evidence overdue for control: " + ctrl.getControlNameSnapshot()
                          + " (was due " + due + ")"
                        : "Evidence due in " + ChronoUnit.DAYS.between(today, due)
                          + " day(s) for control: " + ctrl.getControlNameSnapshot()
                          + " (due " + due + ")";

                notificationService.send(
                        ctrl.getAuditeeAssignedUserId(),
                        subject,
                        message,
                        "AUDIT_CONTROL_INSTANCE",
                        ctrl.getId()
                );
                reminded++;
            }

            log.info("[AUDIT-REMINDER] Sent {} evidence reminder(s) | window=+3d", reminded);

        } catch (Exception e) {
            log.error("[AUDIT-REMINDER] Reminder job failed: {}", e.getMessage(), e);
        }
    }
}
