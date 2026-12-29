package com.kashi.grc.evidence.scheduler;

import com.kashi.grc.evidence.domain.EvidenceRequest;
import com.kashi.grc.evidence.repository.EvidenceRequestRepository;
import com.kashi.grc.evidence.service.EvidenceRequestService;
import com.kashi.grc.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Nightly: re-derive every library request's status (a version goes stale with
 * the calendar, not with an event) and remind owners.
 *
 *   Due soon   once, when the request enters its reminder window
 *   Expired    weekly while it stays expired
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvidenceRequestScheduler {

    private final EvidenceRequestRepository requestRepository;
    private final EvidenceRequestService    requestService;
    private final NotificationService       notificationService;

    @Scheduled(cron = "0 20 2 * * *")
    @Transactional
    public void refresh() {
        int changed = 0, reminded = 0;
        LocalDateTime now = LocalDateTime.now();
        for (EvidenceRequest r : requestRepository.findByIsDeletedFalseAndTenantIdIsNotNull()) {
            try {
                EvidenceRequest.Status before = r.getStatus();
                requestService.recompute(r);
                if (before != r.getStatus()) changed++;
                if (remind(r, now)) reminded++;
                requestRepository.save(r);
            } catch (Exception e) {
                log.warn("[EVIDENCE-LIBRARY] Refresh failed for request {}: {}", r.getId(), e.getMessage());
            }
        }
        log.info("[EVIDENCE-LIBRARY] Nightly refresh | statusChanged={} | reminded={}", changed, reminded);
    }

    private boolean remind(EvidenceRequest r, LocalDateTime now) {
        if (r.getOwnerId() == null) return false;
        LocalDateTime last = r.getLastRemindedAt();
        String msg;
        if (r.getStatus() == EvidenceRequest.Status.DUE_SOON) {
            LocalDateTime windowStart = r.getNextDueAt().minusDays(r.getReminderDays() == null ? 14 : r.getReminderDays());
            if (last != null && last.isAfter(windowStart)) return false;
            msg = "'" + r.getTitle() + "' is due on " + r.getNextDueAt().toLocalDate() + ". Upload the new version before then.";
        } else if (r.getStatus() == EvidenceRequest.Status.EXPIRED) {
            if (last != null && last.isAfter(now.minusDays(7))) return false;
            msg = "'" + r.getTitle() + "' expired on " + r.getNextDueAt().toLocalDate()
                    + ". Audits relying on it are using an out-of-date version.";
        } else {
            return false;
        }
        notificationService.send(r.getOwnerId(), "EVIDENCE_REQUEST_DUE", msg, EvidenceRequestService.ENTITY_TYPE, r.getId());
        r.setLastRemindedAt(now);
        return true;
    }
}
