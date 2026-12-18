package com.kashi.grc.collab.scheduler;

import com.kashi.grc.actionitem.domain.ActionItem;
import com.kashi.grc.collab.domain.CollabMeeting;
import com.kashi.grc.collab.domain.CollabMeetingAttendee;
import com.kashi.grc.collab.domain.CollabPlanItem;
import com.kashi.grc.collab.domain.CollabWorkspace;
import com.kashi.grc.notification.service.NotificationService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Collaboration reminders — the notifications nobody triggers by clicking.
 *
 *   Every 5 minutes   meetings starting in the next 15 minutes → organiser and
 *                     attendees (COLLAB_MEETING_STARTING; opens the meeting
 *                     with the call joined when it is an in-app call). Sent
 *                     once per meeting — reminder_sent_at marks it.
 *   08:10 daily       plan tasks and milestones due tomorrow, or that were due
 *                     yesterday and are not done → their owner (COLLAB_PLAN_DUE).
 *                     Open requests due tomorrow, or due yesterday → their
 *                     assignee (COLLAB_REQUEST_DUE).
 *
 * "Due yesterday" (not "overdue") so an overdue item nudges its owner once,
 * not every morning forever. Archived and deleted workspaces are skipped.
 * No transaction around the sweeps: each notification is its own (so one
 * failure cannot roll back the rest); a failed one is logged and skipped.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CollabReminderScheduler {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private final NotificationService        notificationService;
    private final PlatformTransactionManager transactionManager;
    /** Suspended organisations and people get no reminders — they cannot act on them. */
    private final com.kashi.grc.common.security.AccountAccessService accountAccess;
    private final com.kashi.grc.collab.service.CollabMeetingService meetingService;
    private final com.kashi.grc.collab.service.LiveKitService liveKit;
    private final com.kashi.grc.common.time.TimeZoneService zones;

    @PersistenceContext
    private EntityManager em;

    // ══════════════════════ MEETINGS STARTING SOON ═══════════════════════════

    @Scheduled(cron = "0 */5 * * * *")
    public void meetingsStartingSoon() {
        try {
            LocalDateTime now = LocalDateTime.now();
            List<CollabMeeting> due = em.createQuery("""
                    SELECT m FROM CollabMeeting m
                    WHERE m.isDeleted = false AND m.status = :status AND m.reminderSentAt IS NULL
                      AND m.startsAt > :now AND m.startsAt <= :until
                    """, CollabMeeting.class)
                    .setParameter("status", CollabMeeting.SCHEDULED)
                    .setParameter("now", now)
                    .setParameter("until", now.plusMinutes(15))
                    .getResultList();
            if (due.isEmpty()) return;
            Map<Long, Set<Long>> people = attendees(due.stream().map(CollabMeeting::getId).toList());
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            int sent = 0;
            for (CollabMeeting m : due) {
                if (!accountAccess.tenantOperating(m.getTenantId())) continue;
                // Claim it first, in its own transaction: at most one reminder, even with
                // several backend instances or a send that fails part-way.
                Integer claimed = tx.execute(t -> em.createQuery(
                                "UPDATE CollabMeeting m SET m.reminderSentAt = :now WHERE m.id = :id AND m.reminderSentAt IS NULL")
                        .setParameter("now", now).setParameter("id", m.getId()).executeUpdate());
                if (claimed == null || claimed == 0) continue;
                Set<Long> to = new LinkedHashSet<>();
                if (m.getOrganizerId() != null) to.add(m.getOrganizerId());
                to.addAll(people.getOrDefault(m.getId(), Set.of()));
                // On each person's own clock ("14:00 IST" for one, "12:30 GST" for
                // another) — never the server's UTC.
                for (Long u : to) {
                    String msg = "\"" + m.getTitle() + "\" starts at "
                            + meetingService.at(m.getStartsAt(), "HH:mm", meetingService.zoneOfUser(u))
                            + ("EMBEDDED".equals(m.getProvider()) ? " — join the call from here" : "");
                    if (send(u, m.getTenantId(), "COLLAB_MEETING_STARTING", msg, "COLLAB_MEETING", m.getId())) sent++;
                }
            }
            log.info("[COLLAB-REMINDER] Meetings starting soon | meetings={} | notifications={}", due.size(), sent);
        } catch (Exception e) {
            log.error("[COLLAB-REMINDER] Meeting reminder sweep failed: {}", e.getMessage(), e);
        }
    }

    // ══════════════════════ CALLS THAT HAVE ENDED ═══════════════════════════

    /**
     * A call (Call now, a chat call, a room drop-in) is open-ended: it is on
     * until the last person leaves. Every two minutes, calls that are still
     * open and started more than two minutes ago are checked against the call
     * server; an empty room stamps the call's end — which is what turns it from
     * "Live · Join" into "Ended · 12 min" in chats and lists. If the call
     * server cannot be asked, a call open for 12 hours is closed with no length.
     */
    @Scheduled(cron = "30 */2 * * * *")
    public void closeFinishedCalls() {
        if (!liveKit.enabled()) return;
        try {
            LocalDateTime now = LocalDateTime.now();
            List<CollabMeeting> open = em.createQuery("""
                    SELECT m FROM CollabMeeting m
                    WHERE m.isDeleted = false AND m.kind = 'CALL' AND m.endsAt IS NULL
                      AND m.status <> :cancelled AND m.startsAt < :since
                    """, CollabMeeting.class)
                    .setParameter("cancelled", CollabMeeting.CANCELLED)
                    .setParameter("since", now.minusMinutes(5))
                    .setMaxResults(200)
                    .getResultList();
            if (open.isEmpty()) return;
            List<String> refs = open.stream().map(m -> m.getRoomRef() != null ? m.getRoomRef()
                    : "kashi-t" + m.getTenantId() + "-m" + m.getId()).distinct().toList();
            // Everyone in each room — guests too. participants() lists only
            // signed-in people, so a call where only guests were left looked
            // empty and was closed under them.
            Map<String, List<String>> live = new java.util.HashMap<>();
            for (String r : refs) {
                List<String> ids = liveKit.identities(r);
                if (ids != null) live.put(r, ids);      // null = call server not reachable: unknown
            }
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            int closed = 0;
            for (CollabMeeting m : open) {
                String ref = m.getRoomRef() != null ? m.getRoomRef() : "kashi-t" + m.getTenantId() + "-m" + m.getId();
                List<String> in = live.get(ref);
                // When it emptied is only known if this sweep was watching: it
                // runs every two minutes, so "now" is right for a call that began
                // today. A call older than 12 hours emptied while nobody looked
                // (server down, first run after deploy) — stamping "now" made a
                // 20 Nov room session read "Ended · 677 h". Its end is unknown,
                // so it is recorded as unknown: ends_at = starts_at, which lists
                // show as plain "Ended", with no made-up length.
                boolean stale = m.getStartsAt().isBefore(now.minusHours(12));
                LocalDateTime end;
                if (in != null && in.isEmpty()) end = stale ? m.getStartsAt() : now;
                else if (in == null && stale) end = m.getStartsAt();
                else continue;
                Integer n = tx.execute(t -> em.createQuery(
                                "UPDATE CollabMeeting m SET m.endsAt = :end, m.status = :held WHERE m.id = :id AND m.endsAt IS NULL")
                        .setParameter("end", end).setParameter("held", CollabMeeting.HELD).setParameter("id", m.getId())
                        .executeUpdate());
                if (n != null && n > 0) {
                    closed++;
                    // Not answered → missed calls. Only for a call that ended
                    // just now: an old one found after downtime is history,
                    // and "Missed call" weeks later is noise.
                    if (!stale) {
                        try { meetingService.callFinished(m.getId()); }
                        catch (RuntimeException e) { log.warn("[COLLAB-CALLS] Missed-call check failed | meetingId={} | {}", m.getId(), e.getMessage()); }
                    }
                }
            }
            if (closed > 0) log.info("[COLLAB-CALLS] Calls ended | closed={} | checked={}", closed, open.size());
        } catch (Exception e) {
            log.error("[COLLAB-CALLS] Call end sweep failed: {}", e.getMessage(), e);
        }
    }

    // ══════════════════════ DUE DATES ════════════════════════════════════════

    /**
     * 08:10 every morning — in each ORGANISATION's time zone. It used to be
     * 08:10 on the server's clock (UTC): 13:40 in India, and "tomorrow" meant
     * the UTC tomorrow. Now it runs hourly and takes the organisations where
     * it is 8 o'clock, each with its own today.
     */
    @Scheduled(cron = "0 10 * * * *")
    public void dueDates() {
        for (com.kashi.grc.common.time.TimeZoneService.LocalHour h : zones.tenantsAtHour(8)) {
            LocalDate tomorrow = h.today().plusDays(1);
            LocalDate yesterday = h.today().minusDays(1);
            try {
                planItems(h.tenantId(), tomorrow, yesterday);
            } catch (Exception e) {
                log.error("[COLLAB-REMINDER] Plan due-date sweep failed | tenant={} | {}", h.tenantId(), e.getMessage(), e);
            }
            try {
                requests(h.tenantId(), h.zone(), tomorrow, yesterday);
            } catch (Exception e) {
                log.error("[COLLAB-REMINDER] Request due-date sweep failed | tenant={} | {}", h.tenantId(), e.getMessage(), e);
            }
        }
    }

    private void planItems(Long tenantId, LocalDate tomorrow, LocalDate yesterday) {
        List<Object[]> rows = em.createQuery("""
                SELECT i, w.name FROM CollabPlanItem i, CollabWorkspace w
                WHERE w.id = i.workspaceId AND w.isDeleted = false AND w.status <> :archived
                  AND i.tenantId = :tenant
                  AND i.isDeleted = false AND i.ownerUserId IS NOT NULL AND i.kind <> :phase
                  AND i.status <> :done AND i.plannedEnd IN (:tomorrow, :yesterday)
                """, Object[].class)
                .setParameter("archived", CollabWorkspace.ARCHIVED)
                .setParameter("tenant", tenantId)
                .setParameter("phase", CollabPlanItem.KIND_PHASE)
                .setParameter("done", CollabPlanItem.DONE)
                .setParameter("tomorrow", tomorrow)
                .setParameter("yesterday", yesterday)
                .getResultList();
        int sent = 0;
        for (Object[] r : rows) {
            CollabPlanItem i = (CollabPlanItem) r[0];
            String ws = (String) r[1];
            String msg = tomorrow.equals(i.getPlannedEnd())
                    ? "\"" + i.getTitle() + "\" in " + ws + " is due tomorrow"
                    : "\"" + i.getTitle() + "\" in " + ws + " was due yesterday and is not done";
            if (send(i.getOwnerUserId(), i.getTenantId(), "COLLAB_PLAN_DUE", msg, "COLLAB_WORKSPACE", i.getWorkspaceId())) sent++;
        }
        log.info("[COLLAB-REMINDER] Plan due dates | items={} | notifications={}", rows.size(), sent);
    }

    private void requests(Long tenantId, java.time.ZoneId zone, LocalDate tomorrow, LocalDate yesterday) {
        List<Object[]> rows = em.createQuery("""
                SELECT a, w.name FROM ActionItem a, CollabWorkspace w
                WHERE a.entityType = :type AND w.id = a.entityId AND a.tenantId = :tenant
                  AND w.isDeleted = false AND w.status <> :archived
                  AND a.assignedTo IS NOT NULL AND a.status IN (:open, :working)
                  AND ((a.dueAt >= :tFrom AND a.dueAt < :tTo) OR (a.dueAt >= :yFrom AND a.dueAt < :yTo))
                """, Object[].class)
                .setParameter("type", ActionItem.EntityType.COLLAB_WORKSPACE)
                .setParameter("tenant", tenantId)
                .setParameter("archived", CollabWorkspace.ARCHIVED)
                .setParameter("open", ActionItem.Status.OPEN)
                .setParameter("working", ActionItem.Status.IN_PROGRESS)
                // The organisation's days, as the UTC times the database stores.
                .setParameter("tFrom", com.kashi.grc.common.time.TimeZoneService.startOfDayUtc(tomorrow, zone))
                .setParameter("tTo", com.kashi.grc.common.time.TimeZoneService.startOfDayUtc(tomorrow.plusDays(1), zone))
                .setParameter("yFrom", com.kashi.grc.common.time.TimeZoneService.startOfDayUtc(yesterday, zone))
                .setParameter("yTo", com.kashi.grc.common.time.TimeZoneService.startOfDayUtc(yesterday.plusDays(1), zone))
                .getResultList();
        int sent = 0;
        for (Object[] r : rows) {
            ActionItem a = (ActionItem) r[0];
            String ws = (String) r[1];
            String msg = !a.getDueAt().isBefore(com.kashi.grc.common.time.TimeZoneService.startOfDayUtc(tomorrow, zone))
                    ? "Request \"" + a.getTitle() + "\" in " + ws + " is due tomorrow"
                    : "Request \"" + a.getTitle() + "\" in " + ws + " was due yesterday";
            if (send(a.getAssignedTo(), a.getTenantId(), "COLLAB_REQUEST_DUE", msg, "COLLAB_WORKSPACE", a.getEntityId())) sent++;
        }
        log.info("[COLLAB-REMINDER] Request due dates | requests={} | notifications={}", rows.size(), sent);
    }

    // ══════════════════════ HELPERS ══════════════════════════════════════════

    private Map<Long, Set<Long>> attendees(List<Long> meetingIds) {
        Map<Long, Set<Long>> out = new HashMap<>();
        em.createQuery("SELECT a FROM CollabMeetingAttendee a WHERE a.meetingId IN :ids", CollabMeetingAttendee.class)
                .setParameter("ids", meetingIds)
                .getResultList()
                .forEach(a -> out.computeIfAbsent(a.getMeetingId(), k -> new LinkedHashSet<>()).add(a.getUserId()));
        return out;
    }

    private boolean send(Long userId, Long tenantId, String type, String message, String entityType, Long entityId) {
        if (userId == null) return false;
        // Suspended person, or an organisation that is suspended: skip.
        if (!accountAccess.userOperating(userId, tenantId)) return false;
        try {
            notificationService.send(userId, type, message, entityType, entityId);
            return true;
        } catch (RuntimeException e) {
            log.warn("[COLLAB-REMINDER] Notification failed (non-fatal) | user={} | {} | {}", userId, type, e.getMessage());
            return false;
        }
    }
}