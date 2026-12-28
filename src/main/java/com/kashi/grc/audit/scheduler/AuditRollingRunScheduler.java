package com.kashi.grc.audit.scheduler;

import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.repository.AuditEngagementRepository;
import com.kashi.grc.audit.service.AuditTestRunService;
import com.kashi.grc.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.EnumSet;
import java.util.Set;

/**
 * Continuous (ROLLING) engagements: every night, open the current period's run
 * for each manual test — by the test's frequency — and tell the lead auditor
 * when new ones appear. Automated tests keep filling from their integrations.
 * Nothing is scheduled once the report stage starts.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditRollingRunScheduler {

    private static final Set<AuditEngagement.Status> OPEN = EnumSet.of(
            AuditEngagement.Status.PLANNING, AuditEngagement.Status.FIELDWORK, AuditEngagement.Status.EVIDENCE_REVIEW);

    private final AuditEngagementRepository engagementRepository;
    private final AuditTestRunService       runService;
    private final NotificationService       notificationService;

    @Scheduled(cron = "0 35 2 * * *")
    @Transactional
    public void schedule() {
        LocalDate today = LocalDate.now();
        int total = 0;
        for (AuditEngagement e : engagementRepository.findAll()) {
            if (e.getAuditKind() != AuditEngagement.AuditKind.ROLLING || !OPEN.contains(e.getStatus())) continue;
            try {
                int n = runService.schedulePeriodicRuns(e, today);
                total += n;
                if (n > 0 && e.getLeadAuditorId() != null) {
                    notificationService.send(e.getLeadAuditorId(), "AUDIT_PERIODIC_RUNS_DUE",
                            n + " test run(s) opened for the current period in '" + e.getName() + "'.",
                            "AUDIT_ENGAGEMENT", e.getId());
                }
            } catch (Exception ex) {
                log.warn("[AUDIT-ROLLING] Scheduling failed for engagement {}: {}", e.getId(), ex.getMessage());
            }
        }
        log.info("[AUDIT-ROLLING] Periodic runs opened: {}", total);
    }
}
