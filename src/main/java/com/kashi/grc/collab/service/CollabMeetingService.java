package com.kashi.grc.collab.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kashi.grc.actionitem.domain.ActionItem;
import com.kashi.grc.actionitem.dto.ActionItemRequest;
import com.kashi.grc.actionitem.service.ActionItemService;
import com.kashi.grc.collab.domain.CollabMeeting;
import com.kashi.grc.collab.domain.CollabMeetingAttendee;
import com.kashi.grc.collab.domain.CollabWorkspace;
import com.kashi.grc.collab.domain.CollabWorkspaceMember;
import com.kashi.grc.collab.repository.CollabMeetingAttendeeRepository;
import com.kashi.grc.collab.repository.CollabMeetingRepository;
import com.kashi.grc.collab.repository.CollabProgrammeMemberRepository;
import com.kashi.grc.collab.repository.CollabRoomMemberRepository;
import com.kashi.grc.collab.repository.CollabRoomRepository;
import com.kashi.grc.collab.repository.CollabWorkspaceMemberRepository;
import com.kashi.grc.collab.repository.CollabWorkspaceRepository;
import com.kashi.grc.collab.service.CollabAccessService.Caller;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.notification.service.NotificationService;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.usermanagement.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.ZoneOffset;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import com.kashi.grc.common.service.EmailSenderService;
import org.springframework.beans.factory.annotation.Value;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Collaboration meetings — scheduling, attendees, the record (agenda, minutes,
 * decisions), follow-ups as action items. The call is either a link (Teams,
 * Zoom, Meet or any other) or, with provider EMBEDDED, an in-app call on the
 * self-hosted LiveKit server (CollabCallService issues the join tokens).
 * Kind CALL is a "call now": starts at once, invitees are told to join.
 *
 * ── WHO SEES A MEETING ────────────────────────────────────────────────────────
 *   In a workspace: whoever can see the workspace and the meeting's programme
 *   (every member when it has none) — the same rule as the plan.
 *   Internal (no workspace): its organiser and attendees only.
 *
 * ── WHO RUNS IT ───────────────────────────────────────────────────────────────
 *   Schedule: collab:meeting:manage (internal meetings: the organisation's own
 *   staff only). Edit, record minutes / decisions / attendance, cancel, add
 *   follow-ups: the organiser; in a workspace also its managers and holders
 *   of collab:meeting:manage who can see it; for an internal meeting also
 *   attendees who hold collab:meeting:manage.
 *
 * ── WHO CAN BE INVITED ────────────────────────────────────────────────────────
 *   In a workspace: its members — a firm member only when they are on the
 *   meeting's programme. Internal: the organisation's own staff (HOME
 *   membership), never an invited auditor.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollabMeetingService {

    public static final String PERM_MEETING = "collab:meeting:manage";
    private static final Set<String> KINDS = Set.of("OPENING", "WALKTHROUGH", "STATUS", "CLOSING", "INTERNAL", "OTHER", "CALL");
    private static final Set<String> PROVIDERS = Set.of("NONE", "TEAMS", "ZOOM", "MEET", "OTHER", "EMBEDDED");
    static final String EMBEDDED = "EMBEDDED";

    private final CollabAccessService             access;
    private final CollabWorkspaceService          workspaceService;
    private final CollabWorkspaceRepository       workspaceRepository;
    private final CollabWorkspaceMemberRepository memberRepository;
    private final CollabProgrammeMemberRepository programmeMemberRepository;
    private final CollabMeetingRepository         meetingRepository;
    private final CollabMeetingAttendeeRepository attendeeRepository;
    private final UserRepository                  userRepository;
    private final NotificationService             notificationService;
    private final ActionItemService               actionItemService;
    private final ObjectMapper                    objectMapper;
    private final LiveKitService                  liveKit;
    private final CollabRoomRepository            roomRepository;
    private final CollabRoomMemberRepository      roomMemberRepository;
    private final EmailSenderService              emailSender;
    private final com.kashi.grc.common.jdbc.JdbcBatchInsertHelper batchInsert;
    /** Whose clock: the person's zone, else their organisation's, else the platform's. */
    private final com.kashi.grc.common.time.TimeZoneService zones;

    /** Where links in emails and calendar invites point. */
    @Value("${kashi.app.base-url:http://localhost:3000}")
    private String appBaseUrl;

    /** Join opens this many minutes before a scheduled meeting starts. */
    static final int JOIN_EARLY_MINUTES = 15;

    @PersistenceContext
    private EntityManager em;

    // ══════════════════════ VISIBILITY ═══════════════════════════════════════

    /** Null when the caller may not see it. */
    private CollabWorkspace workspaceIfVisible(Caller c, CollabMeeting m) {
        if (m.getWorkspaceId() == null) return null;
        return workspaceRepository.findByIdAndTenantIdAndIsDeletedFalse(m.getWorkspaceId(), c.tenantId())
                .filter(ws -> access.canSee(c, ws))
                .orElse(null);
    }

    boolean canSee(Caller c, CollabMeeting m) {
        if (!m.getTenantId().equals(c.tenantId())) return false;
        if (m.getWorkspaceId() == null) {
            return c.userId().equals(m.getOrganizerId())
                    || attendeeRepository.findByMeetingIdAndUserId(m.getId(), c.userId()).isPresent()
                    || isRoomMember(c, m);
        }
        CollabWorkspace ws = workspaceIfVisible(c, m);
        if (ws == null) return false;
        return m.getProgrammeId() == null || workspaceService.visibleProgrammes(c, ws).stream()
                .anyMatch(p -> p.getId().equals(m.getProgrammeId()));
    }

    /** Members of a standing room see every meeting held in it, even ones they were not invited to. */
    boolean isRoomMember(Caller c, CollabMeeting m) {
        return m.getRoomId() != null && roomMemberRepository.findByRoomIdAndUserId(m.getRoomId(), c.userId()).isPresent();
    }

    boolean canRun(Caller c, CollabMeeting m) {
        if (!canSee(c, m)) return false;
        if (c.userId().equals(m.getOrganizerId())) return true;
        if (m.getWorkspaceId() == null) return c.holds(PERM_MEETING);   // an attendee who manages meetings
        CollabWorkspace ws = workspaceIfVisible(c, m);
        return ws != null && (access.canManage(c, ws) || c.holds(PERM_MEETING));
    }

    CollabMeeting requireVisible(Caller c, Long meetingId) {
        CollabMeeting m = meetingRepository.findByIdAndTenantIdAndIsDeletedFalse(meetingId, c.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("CollabMeeting", meetingId));
        if (!canSee(c, m)) throw new ResourceNotFoundException("CollabMeeting", meetingId);
        return m;
    }

    private CollabMeeting requireRun(Caller c, Long meetingId) {
        CollabMeeting m = requireVisible(c, meetingId);
        if (!canRun(c, m)) {
            throw new BusinessException("COLLAB_MEETING_DENIED",
                    "Only the organiser or someone who manages meetings can change this meeting", HttpStatus.FORBIDDEN);
        }
        return m;
    }

    // ══════════════════════ READ ═════════════════════════════════════════════

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listForWorkspace(Long workspaceId) {
        Caller c = access.caller();
        CollabWorkspace ws = access.requireVisible(c, workspaceId);
        List<CollabMeeting> list = meetingRepository.findByWorkspaceIdAndIsDeletedFalseOrderByStartsAtDesc(ws.getId())
                .stream().filter(m -> canSee(c, m)).toList();
        return summaries(c, list);
    }

    /** Meetings I organise or attend, in the active organisation (workspace and internal). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> myMeetings(LocalDateTime from, LocalDateTime to) {
        return myMeetings(from, to, null, false, null, null, false, 500);
    }

    /**
     * What I organise or am invited to, filtered IN THE DATABASE (dates,
     * workspace, meetings-vs-calls, title words, order, a row cap) — not
     * loaded whole and filtered here. Visibility is still checked per row.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> myMeetings(LocalDateTime from, LocalDateTime to, Long workspaceId, boolean internalOnly,
                                                String view, String query, boolean newestFirst, int limit) {
        Caller c = access.caller();
        String v = view == null ? null : view.trim().toUpperCase();
        if (v != null && !Set.of("MEETINGS", "CALLS").contains(v)) v = null;
        List<CollabMeeting> list = meetingRepository.findMine(c.tenantId(), c.userId(), from, to,
                        workspaceId, internalOnly, v, query, newestFirst, limit).stream()
                .filter(m -> canSee(c, m))
                .toList();
        return summaries(c, list);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(Long meetingId) {
        Caller c = access.caller();
        CollabMeeting m = requireVisible(c, meetingId);
        Map<String, Object> out = summaries(c, List.of(m)).get(0);
        out.put("agenda", readList(m.getAgendaJson()));
        out.put("minutes", m.getMinutes());
        out.put("decisions", readList(m.getDecisionsJson()));
        out.put("followUps", followUps(c, m));
        // Every date of a repeating meeting, so its page can move between them.
        if (m.getSeriesRef() != null) {
            out.put("series", meetingRepository.findByTenantIdAndSeriesRefAndIsDeletedFalse(c.tenantId(), m.getSeriesRef()).stream()
                    .sorted(Comparator.comparing(CollabMeeting::getStartsAt))
                    .map(x -> {
                        Map<String, Object> e = new LinkedHashMap<>();
                        e.put("id", x.getId());
                        e.put("startsAt", x.getStartsAt());
                        e.put("status", x.getStatus());
                        e.put("hasMinutes", x.getMinutes() != null && !x.getMinutes().isBlank());
                        return e;
                    }).toList());
        }
        return out;
    }

    /** What the caller may schedule — drives the "New meeting" buttons. */
    @Transactional(readOnly = true)
    public Map<String, Object> options() {
        Caller c = access.caller();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("canScheduleInternal", c.holds(PERM_MEETING) && !c.guest());
        // Per workspace: owners and MEMBERS schedule there; the meeting
        // permission covers the rest. The picker lists only these.
        List<Map<String, Object>> wss = access.visibleWorkspaces(c).stream()
                .filter(ws -> CollabWorkspace.ACTIVE.equals(ws.getStatus()))
                .filter(ws -> access.canContribute(c, ws) || c.holds(PERM_MEETING))
                .map(ws -> {
                    Map<String, Object> w = new LinkedHashMap<>();
                    w.put("id", ws.getId());
                    w.put("name", ws.getName());
                    w.put("canSchedule", true);
                    w.put("programmes", workspaceService.visibleProgrammes(c, ws).stream().map(p -> {
                        Map<String, Object> x = new LinkedHashMap<>();
                        x.put("id", p.getId());
                        x.put("name", p.getName());
                        return x;
                    }).toList());
                    return w;
                }).toList();
        out.put("workspaces", wss);
        out.put("canSchedule", c.holds(PERM_MEETING) || !wss.isEmpty());
        return out;
    }

    /** People who can be invited: see the class comment. */
    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> eligibleAttendees(Long workspaceId, Long programmeId) {
        Caller c = access.caller();
        List<Map<String, Object>> out = new ArrayList<>();
        if (workspaceId != null) {
            CollabWorkspace ws = access.requireVisible(c, workspaceId);
            Set<Long> onProgramme = programmeId == null ? null : programmeMemberRepository.findByProgrammeId(programmeId)
                                                                 .stream().map(pm -> pm.getUserId()).collect(Collectors.toSet());
            List<CollabWorkspaceMember> members = memberRepository.findByWorkspaceId(ws.getId());
            Map<Long, User> users = users(members.stream().map(CollabWorkspaceMember::getUserId).collect(Collectors.toSet()));
            for (CollabWorkspaceMember wm : members) {
                if (CollabWorkspaceMember.SIDE_FIRM.equals(wm.getSide()) && onProgramme != null
                        && !onProgramme.contains(wm.getUserId())) continue;
                out.add(person(wm.getUserId(), users.get(wm.getUserId()), wm.getSide()));
            }
        } else {
            if (c.guest()) return List.of();
            List<Object> rows = em.createNativeQuery("""
                    SELECT u.id FROM user_tenant_memberships m JOIN users u ON u.id = m.user_id
                    WHERE m.tenant_id = :t AND m.membership_type = 'HOME' AND m.status = 'ACTIVE'
                      AND (m.access_expires_at IS NULL OR m.access_expires_at > NOW()) AND u.is_deleted = 0
                    """).setParameter("t", c.tenantId()).getResultList();
            Set<Long> ids = rows.stream().map(r -> ((Number) r).longValue()).collect(Collectors.toSet());
            Map<Long, User> users = users(ids);
            ids.forEach(id -> out.add(person(id, users.get(id), CollabWorkspaceMember.SIDE_CLIENT)));
        }
        out.sort(Comparator.comparing(m -> String.valueOf(m.get("name")).toLowerCase()));
        return out;
    }

    // ══════════════════════ WRITE ════════════════════════════════════════════

    @Transactional
    public Map<String, Object> create(Map<String, Object> body) {
        Caller c = access.caller();
        // In a workspace: any owner or MEMBER may schedule. Outside one (an
        // internal meeting): still needs collab:meeting:manage.
        Long wsId = longOrNull(body.get("workspaceId"));
        if (wsId != null) {
            CollabWorkspace ws = access.requireVisible(c, wsId);
            if (!access.canContribute(c, ws) && !c.holds(PERM_MEETING)) {
                throw new BusinessException("COLLAB_NOT_CONTRIBUTOR",
                        "Only members of this workspace can schedule meetings in it", HttpStatus.FORBIDDEN);
            }
        } else {
            access.requirePermission(c, PERM_MEETING);
        }
        String repeat = repeatRule(body.get("repeat"));
        boolean email = !Boolean.FALSE.equals(bool(body.get("emailInvite")));
        if ("NONE".equals(repeat)) {
            CollabMeeting m = createCore(c, body, null, null, null, null, null);
            if (email) emailInvites(m, null, false, null, false);
            return get(m.getId());
        }
        // Repeating: one meeting per occurrence (each keeps its own notes and
        // attendance), tied by series_ref. Invitees are told once.
        LocalDateTime start = dateTime(body.get("startsAt"), true);
        LocalDateTime end = dateTime(body.get("endsAt"), false);
        Duration length = end == null ? null : Duration.between(start, end);
        List<LocalDateTime> starts = occurrences(start, repeat, body.get("repeatUntil"), zoneForOrUser(body.get("timeZone"), c.userId()));
        String series = java.util.UUID.randomUUID().toString();
        String rule = repeat + "|" + untilDate(body.get("repeatUntil"));
        List<CollabMeeting> made = createSeries(c, body, starts, length, null, null, series, rule);
        CollabMeeting first = made.get(0);
        Set<Long> invitees = attendeeRepository.findByMeetingId(first.getId()).stream()
                .map(CollabMeetingAttendee::getUserId).collect(Collectors.toCollection(LinkedHashSet::new));
        notifyAttendees(first, invitees, c.userId(), "You're invited: \"" + first.getTitle() + "\" — "
                + ruleLabel(rule) + ", from " + when(first), "COLLAB_MEETING");
        if (email) emailInvites(first, rule, false, null, false);
        return get(first.getId());
    }

    /**
     * Every occurrence of a repeating meeting, in a handful of statements.
     *
     * Each occurrence used to go through createCore: the workspace and the
     * invitee list were checked again, the meeting saved, saved again for its
     * series rule, and every attendee inserted on its own. About eleven round
     * trips an occurrence — a weekday stand-up to March is 65 occurrences, so
     * 728 queries and 51 seconds, close to the browser's 60-second limit. Past
     * it, the browser reports a failure while the server carries on, and a
     * second click makes a second series.
     *
     * Now: the checks run once, on a draft; the meetings go in as one batch
     * (JdbcBatchInsertHelper — IDENTITY ids defeat Hibernate's batching), the
     * attendees as another. No notifications or emails here: the caller sends
     * one for the whole series.
     */
    List<CollabMeeting> createSeries(Caller c, Map<String, Object> body, List<LocalDateTime> starts, Duration length,
                                     Long roomId, String roomRef, String seriesRef, String seriesRule) {
        if (starts.isEmpty()) throw bad("COLLAB_BAD_TIMES", "The repeat ends before the first meeting");
        Long wsId = longOrNull(body.get("workspaceId"));
        Long progId = longOrNull(body.get("programmeId"));
        CollabWorkspace ws = placement(c, wsId, progId);
        Map<String, Object> firstBody = new LinkedHashMap<>(body);
        firstBody.put("startsAt", starts.get(0).toString());
        firstBody.put("endsAt", length == null ? null : starts.get(0).plus(length).toString());
        CollabMeeting d = draft(c, firstBody, wsId, progId, roomId, roomRef, seriesRef, null);
        d.setSeriesRule(seriesRule);
        Set<Long> invitees = new LinkedHashSet<>(ids(body.get("attendeeUserIds")));
        invitees.add(c.userId());
        checkInvitees(ws, d, invitees);

        java.sql.Timestamp now = java.sql.Timestamp.valueOf(LocalDateTime.now());
        List<Object[]> rows = new ArrayList<>(starts.size());
        for (LocalDateTime t : starts) {
            rows.add(new Object[]{
                    d.getTenantId(), d.getWorkspaceId(), d.getProgrammeId(), d.getEngagementId(), d.getTitle(), d.getKind(),
                    java.sql.Timestamp.valueOf(t), length == null ? null : java.sql.Timestamp.valueOf(t.plus(length)),
                    d.getProvider(), d.getJoinUrl(), d.getRoomRef(), d.getOrganizerId(), d.getAgendaJson(), d.getRoomId(),
                    d.getSeriesRef(), d.getSeriesRule(), d.getTimeZone(), d.getStatus(), c.userId(), c.userId(), false, now, now,
            });
        }
        List<Long> ids = batchInsert.batchInsertAndGetIds(
                "INSERT INTO collab_meetings (tenant_id, workspace_id, programme_id, engagement_id, title, kind, starts_at, ends_at, "
                        + "provider, join_url, room_ref, organizer_id, agenda_json, room_id, series_ref, series_rule, time_zone, status, "
                        + "created_by, updated_by, is_deleted, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", rows);
        if (ids.size() != starts.size()) throw new IllegalStateException("Created " + ids.size() + " of " + starts.size() + " meetings");

        // An in-app meeting outside a room gets its own call: kashi-t{tenant}-m{id}.
        if (EMBEDDED.equals(d.getProvider()) && d.getRoomRef() == null) {
            List<Object[]> refs = new ArrayList<>(ids.size());
            for (Long id : ids) refs.add(new Object[]{"kashi-t" + d.getTenantId() + "-m" + id, id});
            batchInsert.batchUpdate("UPDATE collab_meetings SET room_ref = ? WHERE id = ?", refs);
        }
        List<Object[]> att = new ArrayList<>(ids.size() * invitees.size());
        for (Long id : ids) for (Long u : invitees) att.add(new Object[]{d.getTenantId(), id, u, now, now});
        batchInsert.batchUpdate("INSERT INTO collab_meeting_attendees (tenant_id, meeting_id, user_id, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?)", att);

        List<CollabMeeting> made = new ArrayList<>(meetingRepository.findAllById(ids));
        made.sort(Comparator.comparing(CollabMeeting::getStartsAt));
        log.info("[COLLAB] Series scheduled | series={} | occurrences={} | invitees={} | workspaceId={} | roomId={} | by={}",
                seriesRef, ids.size(), invitees.size(), wsId, roomId, c.userId());
        return made;
    }

    /** Where a meeting may go: a visible, active workspace (and programme), or internal for staff. */
    private CollabWorkspace placement(Caller c, Long wsId, Long progId) {
        if (wsId != null) {
            CollabWorkspace ws = access.requireVisible(c, wsId);
            if (!CollabWorkspace.ACTIVE.equals(ws.getStatus())) throw bad("COLLAB_ARCHIVED", "This workspace is archived");
            if (progId != null && workspaceService.visibleProgrammes(c, ws).stream().noneMatch(p -> p.getId().equals(progId))) {
                throw new ResourceNotFoundException("CollabProgramme", progId);
            }
            return ws;
        }
        if (c.guest()) {
            throw new BusinessException("COLLAB_INTERNAL_ONLY",
                    "Meetings outside a workspace are for the organisation's own staff", HttpStatus.FORBIDDEN);
        }
        if (progId != null) throw bad("COLLAB_BAD_PROGRAMME", "A programme needs a workspace");
        return null;
    }

    /** The meeting as the request describes it, checked but not saved. */
    private CollabMeeting draft(Caller c, Map<String, Object> body, Long wsId, Long progId, Long roomId, String roomRef,
                                String seriesRef, String status) {
        CollabMeeting m = CollabMeeting.builder()
                .workspaceId(wsId)
                .programmeId(progId)
                .engagementId(longOrNull(body.get("engagementId")))
                .title(required(body.get("title"), "A meeting needs a title"))
                .kind(kind(body.get("kind"), wsId == null))
                .startsAt(dateTime(body.get("startsAt"), true))
                .endsAt(dateTime(body.get("endsAt"), false))
                .provider(provider(body.get("provider")))
                .joinUrl(url(body.get("joinUrl")))
                .organizerId(c.userId())
                .agendaJson(writeList(body.get("agenda")))
                .status(status == null ? CollabMeeting.SCHEDULED : status)
                .roomId(roomId)
                .roomRef(roomRef)
                .seriesRef(seriesRef)
                .timeZone(zoneForOrUser(body.get("timeZone"), c.userId()).getId())
                .build();
        m.setTenantId(c.tenantId());
        m.setCreatedBy(c.userId());
        checkTimes(m);
        checkEmbedded(m);
        return m;
    }

    /**
     * Schedules one meeting. Used by create() and by rooms (CollabCallService):
     *   roomId / roomRef   run it in a standing room, on the room's call
     *   seriesRef          tie the occurrences of a repeating meeting together
     *   message            notification to invitees: null = the usual one, "" = none
     *   status             null = SCHEDULED (a drop-in session is created HELD)
     * Who may be invited is checked here either way; the caller decides who may
     * schedule (create() needs collab:meeting:manage, rooms have their own rule).
     */
    CollabMeeting createCore(Caller c, Map<String, Object> body, Long roomId, String roomRef,
                             String seriesRef, String message, String status) {
        Long wsId = longOrNull(body.get("workspaceId"));
        Long progId = longOrNull(body.get("programmeId"));
        CollabWorkspace ws = placement(c, wsId, progId);
        CollabMeeting m = draft(c, body, wsId, progId, roomId, roomRef, seriesRef, status);
        meetingRepository.save(m);
        if (EMBEDDED.equals(m.getProvider()) && m.getRoomRef() == null) { m.setRoomRef(roomRef(m)); meetingRepository.save(m); }

        Set<Long> invitees = new LinkedHashSet<>(ids(body.get("attendeeUserIds")));
        invitees.add(c.userId());
        setAttendees(c, ws, m, invitees);
        if (message == null || !message.isEmpty()) {
            boolean call = "CALL".equals(m.getKind()) && message == null;
            notifyAttendees(m, invitees, c.userId(), message != null ? message : call
                                                                                 ? name(userRepository.findById(c.userId()).orElse(null)) + " started a call: \"" + m.getTitle() + "\" — join now"
                                                                                 : "You're invited: \"" + m.getTitle() + "\" on " + when(m), call ? "COLLAB_CALL" : "COLLAB_MEETING");
        }
        log.info("[COLLAB] Meeting scheduled | id={} | workspaceId={} | roomId={} | by={}", m.getId(), wsId, roomId, c.userId());
        return m;
    }

    /** Cancel this occurrence of a repeating meeting and every later one. */
    @Transactional
    public Map<String, Object> cancelSeries(Long meetingId) { return cancelSeries(meetingId, false); }

    /**
     * End a repeating meeting. By default every occurrence AFTER this one is
     * cancelled ("end the series after this one"); includeThis also cancels
     * this one when it has not started.
     */
    @Transactional
    public Map<String, Object> cancelSeries(Long meetingId, boolean includeThis) {
        Caller c = access.caller();
        CollabMeeting m = requireRun(c, meetingId);
        if (m.getSeriesRef() == null) throw bad("COLLAB_NOT_SERIES", "This meeting does not repeat");
        // "This occurrence and every later one" quietly included an occurrence
        // that had ALREADY HAPPENED. The daily stand-up runs, everybody attends,
        // it overruns, the organiser then opens today's page and clicks "Stop
        // repeating" to end the recurrence — and today's attended meeting is
        // flipped to CANCELLED along with the future ones. Struck through in the
        // list, attendance locked, minutes locked, and the record now says a
        // meeting that demonstrably took place never did.
        //
        // Stopping a recurrence is a statement about the FUTURE. An occurrence
        // that has already started is history and is left exactly as it is.
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime firstCancelled = null;
        int n = 0;
        for (CollabMeeting x : meetingRepository.findByTenantIdAndSeriesRefAndIsDeletedFalse(c.tenantId(), m.getSeriesRef())) {
            if (x.getStartsAt().isBefore(m.getStartsAt()) || !CollabMeeting.SCHEDULED.equals(x.getStatus())) continue;
            if (!includeThis && x.getId().equals(m.getId())) continue;
            if (!x.getStartsAt().isAfter(now)) continue;   // already began — not ours to rewrite
            if (firstCancelled == null || x.getStartsAt().isBefore(firstCancelled)) firstCancelled = x.getStartsAt();
            x.setStatus(CollabMeeting.CANCELLED);
            x.setUpdatedBy(c.userId());
            meetingRepository.save(x);
            n++;
        }
        Set<Long> att = attendeeRepository.findByMeetingId(m.getId()).stream().map(CollabMeetingAttendee::getUserId).collect(Collectors.toSet());
        notifyAttendees(m, att, c.userId(), "\"" + m.getTitle() + "\" no longer repeats — " + n + " upcoming occurrence(s) "
                + (includeThis ? "from " : "after ") + when(m) + " cancelled");
        if (n > 0) emailInvites(m, m.getSeriesRule(), true, firstCancelled, true);
        Map<String, Object> out = get(m.getId());
        out.put("cancelled", n);
        return out;
    }

    @Transactional
    public Map<String, Object> update(Long meetingId, Map<String, Object> body) {
        Caller c = access.caller();
        CollabMeeting m = requireRun(c, meetingId);
        CollabWorkspace ws = workspaceIfVisible(c, m);
        LocalDateTime oldStart = m.getStartsAt();
        LocalDateTime oldEnd = m.getEndsAt();
        // Two people editing the notes at once: the later save is refused instead
        // of silently wiping the other person's agenda points or minutes.
        if (body.get("expectedUpdatedAt") != null && m.getUpdatedAt() != null
                && (body.containsKey("agenda") || body.containsKey("minutes") || body.containsKey("decisions"))) {
            LocalDateTime seen = dateTime(body.get("expectedUpdatedAt"), false);
            if (seen != null && !seen.truncatedTo(ChronoUnit.SECONDS).equals(m.getUpdatedAt().truncatedTo(ChronoUnit.SECONDS))) {
                throw new BusinessException("COLLAB_STALE",
                        "Someone else changed this meeting a moment ago. It has been refreshed — make your change again.", HttpStatus.CONFLICT);
            }
        }
        if (body.containsKey("timeZone")) { String z = zoneId(body.get("timeZone")); if (z != null) m.setTimeZone(z); }

        if (body.containsKey("title"))    m.setTitle(required(body.get("title"), "A meeting needs a title"));
        if (body.containsKey("kind"))     m.setKind(kind(body.get("kind"), m.getWorkspaceId() == null));
        if (body.containsKey("startsAt")) {
            LocalDateTime start = dateTime(body.get("startsAt"), true);
            if (!Objects.equals(start, m.getStartsAt())) m.setReminderSentAt(null);   // moved: remind again
            m.setStartsAt(start);
        }
        if (body.containsKey("endsAt"))   m.setEndsAt(dateTime(body.get("endsAt"), false));
        if (body.containsKey("provider")) m.setProvider(provider(body.get("provider")));
        if (body.containsKey("joinUrl"))  m.setJoinUrl(url(body.get("joinUrl")));
        if (body.containsKey("engagementId")) m.setEngagementId(longOrNull(body.get("engagementId")));
        if (body.containsKey("agenda"))    m.setAgendaJson(writeList(body.get("agenda")));
        boolean minutesNew = body.containsKey("minutes") && (m.getMinutes() == null || m.getMinutes().isBlank())
                && str(body.get("minutes")) != null && !str(body.get("minutes")).isBlank();
        if (body.containsKey("minutes"))   m.setMinutes(str(body.get("minutes")));
        if (body.containsKey("decisions")) m.setDecisionsJson(writeList(body.get("decisions")));
        if (body.containsKey("status")) {
            String s = str(body.get("status"));
            if (!Set.of(CollabMeeting.SCHEDULED, CollabMeeting.HELD, CollabMeeting.CANCELLED).contains(s)) {
                throw bad("COLLAB_BAD_STATUS", "Status must be SCHEDULED, HELD or CANCELLED");
            }
            // A meeting people actually attended cannot be cancelled. Cancelling
            // is a statement that it will not happen; once somebody has joined,
            // that is no longer available as a fact. "Mark held" is the honest
            // button, and the error says so rather than just refusing.
            //
            // Deliberately narrow: an EMPTY past meeting can still be cancelled,
            // because "nobody came" is a reasonable thing to record, and a future
            // meeting is untouched by this.
            if (CollabMeeting.CANCELLED.equals(s) && !CollabMeeting.CANCELLED.equals(m.getStatus())) {
                boolean attended = attendeeRepository.findByMeetingId(m.getId()).stream()
                        .anyMatch(a -> Boolean.TRUE.equals(a.getAttended()));
                if (attended) {
                    throw bad("COLLAB_ALREADY_HELD",
                            "People joined this meeting, so it cannot be cancelled. Mark it held instead.");
                }
            }
            m.setStatus(s);
        }
        checkTimes(m);
        checkEmbedded(m);
        if (EMBEDDED.equals(m.getProvider()) && m.getRoomRef() == null) m.setRoomRef(roomRef(m));
        m.setUpdatedBy(c.userId());
        meetingRepository.save(m);
        boolean timeChanged = !Objects.equals(oldStart, m.getStartsAt()) || !Objects.equals(oldEnd, m.getEndsAt());
        int moved = m.getSeriesRef() != null && Boolean.TRUE.equals(bool(body.get("applyToFollowing")))
                ? applyToFollowing(c, m, oldStart) : 0;

        Set<Long> current = attendeeRepository.findByMeetingId(m.getId()).stream()
                .map(CollabMeetingAttendee::getUserId).collect(Collectors.toCollection(LinkedHashSet::new));
        if (body.containsKey("attendeeUserIds")) {
            Set<Long> wanted = new LinkedHashSet<>(ids(body.get("attendeeUserIds")));
            wanted.add(m.getOrganizerId());
            Set<Long> added = new LinkedHashSet<>(wanted);
            added.removeAll(current);
            setAttendees(c, ws, m, wanted);
            notifyAttendees(m, added, c.userId(), "You're invited: \"" + m.getTitle() + "\" on " + when(m));
            current = wanted;
        }
        if (body.containsKey("attended") && body.get("attended") instanceof Map<?, ?> att) {
            for (CollabMeetingAttendee a : attendeeRepository.findByMeetingId(m.getId())) {
                Object v = att.get(String.valueOf(a.getUserId()));
                if (v != null) { a.setAttended(Boolean.parseBoolean(v.toString())); attendeeRepository.save(a); }
            }
        }
        if (!Objects.equals(oldStart, m.getStartsAt()) && !CollabMeeting.CANCELLED.equals(m.getStatus())) {
            notifyAttendees(m, current, c.userId(), "\"" + m.getTitle() + "\" moved to " + when(m)
                    + (moved > 0 ? " (and " + moved + " later occurrence" + (moved == 1 ? "" : "s") + ")" : ""));
        }
        if (timeChanged && !isCall(m) && !CollabMeeting.CANCELLED.equals(m.getStatus())) {
            emailInvites(m, moved > 0 ? m.getSeriesRule() : null, false, m.getSeriesRef() != null ? oldStart : null, moved > 0);
        }
        if (minutesNew) {
            notifyAttendees(m, current, c.userId(), "Minutes are up for \"" + m.getTitle() + "\" (" + when(m) + ")", "COLLAB_MEETING_MINUTES");
        }
        if (body.containsKey("status") && CollabMeeting.CANCELLED.equals(m.getStatus())) {
            notifyAttendees(m, current, c.userId(), "\"" + m.getTitle() + "\" on " + when(m) + " was cancelled");
            if (!isCall(m)) emailInvites(m, null, true, m.getSeriesRef() != null ? m.getStartsAt() : null, false);
        }
        return get(m.getId());
    }

    /** A follow-up from the meeting: an action item on it, in the assignee's inbox. */
    @Transactional
    public Map<String, Object> addFollowUp(Long meetingId, Map<String, Object> body) {
        Caller c = access.caller();
        CollabMeeting m = requireRun(c, meetingId);
        Long assignee = longOrNull(body.get("assigneeUserId"));
        if (assignee == null) throw bad("COLLAB_ASSIGNEE_REQUIRED", "Choose who the follow-up is for");
        boolean attendee = attendeeRepository.findByMeetingIdAndUserId(m.getId(), assignee).isPresent();
        boolean eligible = attendee || eligibleAttendees(m.getWorkspaceId(), m.getProgrammeId()).stream()
                .anyMatch(p -> assignee.equals(p.get("userId")));
        if (!eligible) throw bad("COLLAB_ASSIGNEE_NOT_ALLOWED", "This person cannot be given work from this meeting");

        ActionItemRequest req = new ActionItemRequest();
        req.setAssignedTo(assignee);
        req.setSourceType(ActionItem.SourceType.SYSTEM);
        req.setSourceId(m.getId());
        req.setEntityType(ActionItem.EntityType.COLLAB_MEETING);
        req.setEntityId(m.getId());
        if (m.getWorkspaceId() != null) {
            req.setParentEntityType(ActionItem.EntityType.COLLAB_WORKSPACE);
            req.setParentEntityId(m.getWorkspaceId());
        }
        req.setTitle(required(body.get("title"), "A follow-up needs a title"));
        req.setDescription(str(body.get("description")));
        String due = str(body.get("dueDate"));
        if (due != null && !due.isBlank()) req.setDueAt(due.substring(0, Math.min(10, due.length())) + "T23:59:00");
        req.setNavContext(navContext("/collaboration/meetings/" + m.getId()));
        actionItemService.create(req, c.userId(), c.tenantId());
        notifyAttendees(m, List.of(assignee), c.userId(), "Follow-up for you from \"" + m.getTitle() + "\": " + req.getTitle()
                + (req.getDueAt() != null ? " (due " + req.getDueAt().substring(0, 10) + ")" : ""), "COLLAB_MEETING_FOLLOWUP");
        return get(m.getId());
    }

    // ══════════════════════ HELPERS ══════════════════════════════════════════

    /** Everyone invited must be allowed in: workspace members (programme for the firm), or staff for internal. */
    private void checkInvitees(CollabWorkspace ws, CollabMeeting m, Set<Long> userIds) {
        Set<Long> allowed = eligibleAttendees(m.getWorkspaceId(), m.getProgrammeId()).stream()
                .map(p -> (Long) p.get("userId")).collect(Collectors.toSet());
        allowed.add(m.getOrganizerId());
        for (Long id : userIds) {
            if (!allowed.contains(id)) {
                throw bad("COLLAB_ATTENDEE_NOT_ALLOWED", ws != null
                        ? "Attendees must be workspace members (the firm's people: on the meeting's programme)"
                        : "Internal meetings are for the organisation's own staff");
            }
        }
    }

    private void setAttendees(Caller c, CollabWorkspace ws, CollabMeeting m, Set<Long> userIds) {
        checkInvitees(ws, m, userIds);
        List<CollabMeetingAttendee> existing = attendeeRepository.findByMeetingId(m.getId());
        for (CollabMeetingAttendee a : existing) if (!userIds.contains(a.getUserId())) attendeeRepository.delete(a);
        Set<Long> have = existing.stream().map(CollabMeetingAttendee::getUserId).collect(Collectors.toSet());
        for (Long id : userIds) {
            if (have.contains(id)) continue;
            CollabMeetingAttendee a = CollabMeetingAttendee.builder().meetingId(m.getId()).userId(id).build();
            a.setTenantId(m.getTenantId());
            attendeeRepository.save(a);
        }
    }

    /**
     * Can the in-app call for this meeting be joined right now?
     *
     * -- WHY THE SERVER ANSWERS THIS ------------------------------------------
     *
     * The browser used to decide, in Meetings.jsx:
     *
     *     callOpen = (m) => m.inApp && m.status === 'SCHEDULED'
     *                       && new Date(m.endsAt).getTime() + 2h >= Date.now()
     *
     * That is clock arithmetic across two machines on a value that carries no
     * zone. startsAt/endsAt are LocalDateTime, so they serialise as a bare
     * "2026-10-08T10:52:00" and new Date() reads them as BROWSER-local.
     *
     * A meeting the user scheduled is immune, because their own browser wrote
     * that wall-clock string and reads the same one back. An AD-HOC call is not:
     * callNow stamps it with the SERVER's clock. With a UTC server and IST
     * users, endsAt arrives looking 5h30m in the past, sails past the two-hour
     * grace, and callOpen is false the instant the "join now" notification is
     * clicked. Hence "it just notifies, and there is no way to join" — while a
     * scheduled meeting works perfectly.
     *
     * Here both sides of the comparison come from the same clock, so the
     * arithmetic is simply correct, in any deployment zone.
     *
     * -- WHY HELD COUNTS -----------------------------------------------------
     *
     * The old rule demanded SCHEDULED, which excluded two real cases: a room
     * drop-in session is CREATED as HELD (CollabCallService.joinRoom), so it
     * could never be joined from a meeting row; and now that joining promotes a
     * started meeting to HELD, the first person in would otherwise shut the door
     * behind them. Only CANCELLED blocks a join — which is exactly the rule
     * joinMeeting already enforces when it issues the token, so the button and
     * the endpoint can no longer disagree.
     */
    boolean joinable(CollabMeeting m) {
        if (!EMBEDDED.equals(m.getProvider()) || CollabMeeting.CANCELLED.equals(m.getStatus())) return false;
        LocalDateTime now = LocalDateTime.now();
        if (isCall(m)) return !callEnded(m, now);
        // A scheduled meeting is "on" from 15 minutes before its start until two
        // hours after its end — so a list never offers Join on next week's
        // meeting, and the Join that does show means "it's happening now".
        LocalDateTime end = m.getEndsAt() != null ? m.getEndsAt() : m.getStartsAt().plusHours(1);
        return !now.isBefore(m.getStartsAt().minusMinutes(JOIN_EARLY_MINUTES)) && !now.isAfter(end.plusHours(2));
    }

    /**
     * May the call be entered at all? Early is fine (the meeting page offers
     * "Join early"), and an ended call can be picked up again. Only a
     * cancelled meeting, or one long over, says no.
     */
    boolean canJoin(CollabMeeting m) {
        if (!EMBEDDED.equals(m.getProvider()) || CollabMeeting.CANCELLED.equals(m.getStatus())) return false;
        if (isCall(m)) return true;
        LocalDateTime end = m.getEndsAt() != null ? m.getEndsAt() : m.getStartsAt().plusHours(1);
        return !LocalDateTime.now().isAfter(end.plusHours(2));
    }

    /** An ad-hoc call (Call now, a chat call, a room drop-in) — not a scheduled meeting. */
    static boolean isCall(CollabMeeting m) { return "CALL".equals(m.getKind()); }

    /** A call is open-ended until its end is stamped (the last person left — CollabReminderScheduler). */
    /** Notification types for calls — in-app only (notification_email_rules suppresses their emails, MISSED aside). */
    public static final String CALL_DECLINED = "COLLAB_CALL_DECLINED";
    public static final String CALL_MISSED = "COLLAB_CALL_MISSED";

    /** The LiveKit room a meeting's call runs in. */
    static String callRef(CollabMeeting m) { return m.getRoomRef() != null ? m.getRoomRef() : roomRef(m); }

    /**
     * A call nobody answered: only whoever started it ever joined. Room
     * drop-ins never count — nobody was rung, people just did not drop in.
     */
    static boolean unanswered(CollabMeeting m, Collection<CollabMeetingAttendee> att) {
        if (!isCall(m) || m.getRoomId() != null) return false;
        return att.stream().noneMatch(a -> Boolean.TRUE.equals(a.getAttended()) && !a.getUserId().equals(m.getOrganizerId()));
    }

    /**
     * A call has just ended (the caller left, or the sweep found it empty). If
     * nobody answered, everyone who was rung — and did not press Decline —
     * gets a missed call. Also clears their ringing card if it is still up.
     * Returns how many were told.
     */
    @Transactional
    public int callFinished(Long meetingId) {
        CollabMeeting m = meetingRepository.findById(meetingId).orElse(null);
        if (m == null || m.isDeleted()) return 0;
        List<CollabMeetingAttendee> att = attendeeRepository.findByMeetingId(m.getId());
        if (!unanswered(m, att)) return 0;
        String who = name(userRepository.findById(m.getOrganizerId()).orElse(null));
        int n = 0;
        for (CollabMeetingAttendee a : att) {
            if (a.getUserId().equals(m.getOrganizerId()) || "DECLINED".equals(a.getResponse())) continue;
            try {
                notificationService.send(a.getUserId(), CALL_MISSED, "Missed call from " + who + ": \"" + m.getTitle() + "\"", "COLLAB_MEETING", m.getId());
                n++;
            } catch (RuntimeException e) {
                log.warn("[COLLAB] Missed-call notification failed (non-fatal) | user={} | {}", a.getUserId(), e.getMessage());
            }
        }
        if (n > 0) log.info("[COLLAB] Call not answered | meetingId={} | missed={}", m.getId(), n);
        return n;
    }

    static boolean callEnded(CollabMeeting m, LocalDateTime now) {
        return m.getEndsAt() != null && !m.getEndsAt().isAfter(now);
    }

    List<Map<String, Object>> summaries(Caller c, List<CollabMeeting> list) {
        if (list.isEmpty()) return new ArrayList<>();
        Map<Long, List<CollabMeetingAttendee>> att = attendeeRepository
                .findByMeetingIdIn(list.stream().map(CollabMeeting::getId).toList()).stream()
                .collect(Collectors.groupingBy(CollabMeetingAttendee::getMeetingId));
        Set<Long> userIds = new HashSet<>();
        att.values().forEach(l -> l.forEach(a -> userIds.add(a.getUserId())));
        list.forEach(m -> userIds.add(m.getOrganizerId()));
        Map<Long, User> users = users(userIds);
        Map<Long, String> wsNames = new HashMap<>();
        workspaceRepository.findAllById(list.stream().map(CollabMeeting::getWorkspaceId).filter(Objects::nonNull)
                .collect(Collectors.toSet())).forEach(w -> wsNames.put(w.getId(), w.getName()));
        Map<Long, String> roomNames = new HashMap<>();
        roomRepository.findAllById(list.stream().map(CollabMeeting::getRoomId).filter(Objects::nonNull)
                .collect(Collectors.toSet())).forEach(r -> roomNames.put(r.getId(), r.getName()));
        Map<Long, String> sides = new HashMap<>();
        for (Long wsId : wsNames.keySet()) {
            memberRepository.findByWorkspaceId(wsId).forEach(wm -> sides.putIfAbsent(wm.getUserId(), wm.getSide()));
        }

        LocalDateTime now = LocalDateTime.now();
        // Who is in each call that is on right now — asked for at most ten rooms per list.
        List<String> refs = list.stream().filter(this::joinable)
                .map(m -> m.getRoomRef() != null ? m.getRoomRef() : roomRef(m)).distinct().limit(10).toList();
        Map<String, List<Long>> live = refs.isEmpty() ? Map.of() : liveKit.participants(refs);
        Map<Long, String> mine = new HashMap<>();
        att.values().forEach(l -> l.forEach(a -> {
            if (c.userId().equals(a.getUserId()) && a.getResponse() != null) mine.put(a.getMeetingId(), a.getResponse());
        }));

        List<Map<String, Object>> out = new ArrayList<>();
        for (CollabMeeting m : list) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", m.getId());
            x.put("workspaceId", m.getWorkspaceId());
            x.put("workspaceName", m.getWorkspaceId() == null ? null : wsNames.get(m.getWorkspaceId()));
            x.put("programmeId", m.getProgrammeId());
            x.put("engagementId", m.getEngagementId());
            x.put("title", m.getTitle());
            x.put("kind", m.getKind());
            x.put("startsAt", m.getStartsAt());
            x.put("endsAt", m.getEndsAt());
            x.put("provider", m.getProvider());
            x.put("joinUrl", m.getJoinUrl());
            x.put("inApp", EMBEDDED.equals(m.getProvider()));
            x.put("roomId", m.getRoomId());
            x.put("roomName", m.getRoomId() == null ? null : roomNames.get(m.getRoomId()));
            x.put("repeats", m.getSeriesRef() != null);
            x.put("seriesRef", m.getSeriesRef());
            x.put("seriesRule", m.getSeriesRule());
            x.put("status", m.getStatus());
            x.put("organizerId", m.getOrganizerId());
            x.put("organizerName", name(users.get(m.getOrganizerId())));
            x.put("attendees", att.getOrDefault(m.getId(), List.of()).stream().map(a -> {
                Map<String, Object> p = person(a.getUserId(), users.get(a.getUserId()),
                        sides.getOrDefault(a.getUserId(), CollabWorkspaceMember.SIDE_CLIENT));
                p.put("attended", a.getAttended());
                p.put("response", a.getResponse());
                return p;
            }).toList());
            x.put("joinable", joinable(m));
            x.put("canJoin", canJoin(m));
            x.put("isCall", isCall(m));
            if (isCall(m)) {
                boolean ended = callEnded(m, now);
                // MISSED: over, and nobody but the caller ever came — the chat
                // card says "No answer" to the caller and "Missed call" to the rest.
                x.put("callState", !ended ? "LIVE" : unanswered(m, att.getOrDefault(m.getId(), List.of())) ? "MISSED" : "ENDED");
                // ends_at = starts_at means "ended, length unknown" (see CollabReminderScheduler): no number.
                x.put("durationMinutes", ended && m.getEndsAt().isAfter(m.getStartsAt())
                        ? Long.valueOf(Math.max(1L, Duration.between(m.getStartsAt(), m.getEndsAt()).toMinutes())) : null);
            }
            String ref = EMBEDDED.equals(m.getProvider()) ? (m.getRoomRef() != null ? m.getRoomRef() : roomRef(m)) : null;
            List<Long> in = ref == null ? null : live.get(ref);
            x.put("liveCount", in == null ? null : in.size());
            x.put("timeZone", zoneOf(m).getId());
            x.put("updatedAt", m.getUpdatedAt());
            x.put("myResponse", mine.get(m.getId()));
            x.put("canRun", canRun(c, m));
            x.put("hasMinutes", m.getMinutes() != null && !m.getMinutes().isBlank());
            out.add(x);
        }
        return out;
    }

    /** How many follow-ups each meeting has — one query for a whole list (the room's session history). */
    Map<Long, Long> followUpCounts(Long tenantId, Collection<Long> meetingIds) {
        Map<Long, Long> out = new HashMap<>();
        if (meetingIds == null || meetingIds.isEmpty()) return out;
        List<Object[]> rows = em.createQuery("""
                SELECT a.entityId, COUNT(a) FROM ActionItem a
                WHERE a.tenantId = :t AND a.entityType = :et AND a.entityId IN :ids
                GROUP BY a.entityId
                """, Object[].class)
                .setParameter("t", tenantId)
                .setParameter("et", ActionItem.EntityType.COLLAB_MEETING)
                .setParameter("ids", meetingIds)
                .getResultList();
        for (Object[] r : rows) out.put(((Number) r[0]).longValue(), ((Number) r[1]).longValue());
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> followUps(Caller c, CollabMeeting m) {
        List<ActionItem> items = em.createQuery("""
                SELECT a FROM ActionItem a
                WHERE a.tenantId = :t AND a.entityType = :et AND a.entityId = :id
                ORDER BY a.id
                """, ActionItem.class)
                .setParameter("t", m.getTenantId())
                .setParameter("et", ActionItem.EntityType.COLLAB_MEETING)
                .setParameter("id", m.getId())
                .getResultList();
        Map<Long, User> users = users(items.stream().map(ActionItem::getAssignedTo).filter(Objects::nonNull)
                .collect(Collectors.toSet()));
        return items.stream().map(a -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", a.getId());
            x.put("title", a.getTitle());
            x.put("description", a.getDescription());
            x.put("assigneeUserId", a.getAssignedTo());
            x.put("assigneeName", a.getAssignedTo() == null ? null : name(users.get(a.getAssignedTo())));
            x.put("status", a.getStatus() == null ? null : a.getStatus().name());
            x.put("dueAt", a.getDueAt());
            return x;
        }).toList();
    }

    private void notifyAttendees(CollabMeeting m, Collection<Long> userIds, Long actor, String message) {
        notifyAttendees(m, userIds, actor, message, "COLLAB_MEETING");
    }

    /**
     * Always about the MEETING, so the notification opens its page
     * (CollabNotificationRoutes); COLLAB_CALL / COLLAB_MEETING_STARTING open
     * it with the call joined.
     */
    void notifyAttendees(CollabMeeting m, Collection<Long> userIds, Long actor, String message, String type) {
        // Messages carry the time as when(m) — the meeting's zone. Each person
        // reads it on THEIR clock: an auditor in Dubai invited to a 10:00 IST
        // meeting reads "08:30 GST", not a time they have to convert.
        String base = when(m);
        for (Long u : userIds) {
            if (u == null || u.equals(actor)) continue;
            try {
                ZoneId theirs = zones.forUser(u);
                String text = theirs.equals(zoneOf(m)) || !message.contains(base) ? message : message.replace(base, when(m, theirs));
                notificationService.send(u, type, text, "COLLAB_MEETING", m.getId());
            } catch (RuntimeException e) {
                log.warn("[COLLAB] Meeting notification failed (non-fatal) | meeting={} | {}", m.getId(), e.getMessage());
            }
        }
    }

    private Map<String, Object> person(Long id, User u, String side) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", id);
        p.put("name", name(u));
        p.put("email", u == null ? null : u.getEmail());
        p.put("side", side);
        return p;
    }

    private Map<Long, User> users(Set<Long> ids) {
        Map<Long, User> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        userRepository.findAllById(ids).forEach(u -> out.put(u.getId(), u));
        return out;
    }

    private static String name(User u) {
        if (u == null) return "Unknown user";
        String n = ((u.getFirstName() == null ? "" : u.getFirstName()) + " "
                + (u.getLastName() == null ? "" : u.getLastName())).trim();
        return n.isEmpty() ? u.getEmail() : n;
    }

    private List<Object> readList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try { return objectMapper.readValue(json, new TypeReference<List<Object>>() {}); }
        catch (Exception e) { return List.of(); }
    }

    private String writeList(Object v) {
        if (v == null) return null;
        if (!(v instanceof Collection<?>)) throw bad("COLLAB_BAD_LIST", "Expected a list");
        try {
            String s = objectMapper.writeValueAsString(v);
            if (s.length() > 200_000) throw bad("COLLAB_TOO_LONG", "That is too long to save");
            return s;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw bad("COLLAB_BAD_LIST", "Could not save the list");
        }
    }

    private String navContext(String route) {
        try { return objectMapper.writeValueAsString(Map.of("route", route)); }
        catch (Exception e) { return null; }
    }

    /** An in-app call needs the call server; it has no external link. */
    private void checkEmbedded(CollabMeeting m) {
        if (!EMBEDDED.equals(m.getProvider())) return;
        if (!liveKit.enabled()) {
            throw new BusinessException("COLLAB_CALLS_OFF", "In-app calls are not set up on this server", HttpStatus.SERVICE_UNAVAILABLE);
        }
        m.setJoinUrl(null);
    }

    static String roomRef(CollabMeeting m) { return "kashi-t" + m.getTenantId() + "-m" + m.getId(); }

    private static void checkTimes(CollabMeeting m) {
        if (m.getEndsAt() != null && m.getEndsAt().isBefore(m.getStartsAt())) {
            throw bad("COLLAB_BAD_TIMES", "The meeting ends before it starts");
        }
    }

    /** When it starts, written in the meeting's own zone: "2 Dec 2026, 14:00 IST". */
    String when(CollabMeeting m) {
        return at(m, m.getStartsAt(), "d MMM yyyy, HH:mm");
    }

    /** When it starts, on a given person's clock — what THEY read in their notification or email. */
    String when(CollabMeeting m, ZoneId zone) {
        return at(m.getStartsAt(), "d MMM yyyy, HH:mm", zone);
    }

    /** A server wall-clock time written in the meeting's zone, with the zone's short name. */
    public String at(CollabMeeting m, LocalDateTime t, String pattern) {
        return at(t, pattern, zoneOf(m));
    }

    /** A server wall-clock (UTC) time written in any zone, with the zone's short name. */
    public String at(LocalDateTime t, String pattern, ZoneId zone) {
        ZonedDateTime z = t.atZone(ZoneId.systemDefault()).withZoneSameInstant(zone);
        return z.format(DateTimeFormatter.ofPattern(pattern + " z", Locale.ENGLISH));
    }

    /**
     * Midnight of a date on the CALLER's clock, as the UTC time the database
     * stores. The browser asks for "meetings from 19 Dec"; that is midnight in
     * India (18 Dec, 18:30 UTC), not midnight UTC — which hid anything before
     * 05:30 in the morning from "today".
     */
    public LocalDateTime startOfDay(LocalDate d) {
        ZoneId z = zones.forUser(access.caller().userId());
        return d.atStartOfDay(z).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }

    /** Today on the caller's clock. */
    public LocalDate today() {
        return LocalDate.now(zones.forUser(access.caller().userId()));
    }

    /** An organisation's zone — what "today" means for its rooms and reminders. */
    public ZoneId zoneOfTenant(Long tenantId) { return zones.forTenant(tenantId); }

    /** The zone a person reads times in (theirs, their organisation's, or the platform's). */
    public ZoneId zoneOfUser(Long userId) { return zones.forUser(userId); }

    /** The meeting's zone — saved with it; older meetings use their organisation's. */
    public ZoneId zoneOf(CollabMeeting m) {
        ZoneId z = com.kashi.grc.common.time.TimeZoneService.parse(m.getTimeZone());
        return z != null ? z : zones.forTenant(m.getTenantId());
    }

    ZoneId zoneFor(String id) {
        ZoneId z = com.kashi.grc.common.time.TimeZoneService.parse(id);
        return z != null ? z : zones.platformDefault();
    }

    /** The zone a request names, else the person's own — never the server's UTC. */
    ZoneId zoneForOrUser(Object requested, Long userId) {
        ZoneId z = com.kashi.grc.common.time.TimeZoneService.parse(requested == null ? null : requested.toString());
        return z != null ? z : zones.forUser(userId);
    }

    /** A valid IANA zone id, or null. */
    static String zoneId(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        try { return ZoneId.of(o.toString().trim()).getId(); } catch (RuntimeException e) { return null; }
    }

    static String repeatRule(Object o) {
        String r = o == null || o.toString().isBlank() ? "NONE" : o.toString().trim().toUpperCase();
        if (!Set.of("NONE", "DAILY", "WEEKDAYS", "WEEKLY").contains(r)) {
            throw bad("COLLAB_BAD_REPEAT", "Repeat must be NONE, DAILY, WEEKDAYS or WEEKLY");
        }
        return r;
    }

    static String untilDate(Object o) {
        try { return LocalDate.parse(String.valueOf(o).trim().substring(0, 10)).toString(); }
        catch (RuntimeException e) { throw bad("COLLAB_BAD_DATE", "Choose the date the meeting repeats until"); }
    }

    /**
     * Every occurrence's start, as this server's wall clock. The days are
     * stepped in the ORGANISER's zone, so "every weekday at 10:00" stays 10:00
     * on their Monday-to-Friday whatever zone the server runs in.
     */
    static List<LocalDateTime> occurrences(LocalDateTime start, String repeat, Object untilRaw, ZoneId zone) {
        LocalDate until = LocalDate.parse(untilDate(untilRaw));
        ZonedDateTime first = start.atZone(ZoneId.systemDefault()).withZoneSameInstant(zone);
        if (until.isBefore(first.toLocalDate())) throw bad("COLLAB_BAD_DATE", "The repeat end date is before the first meeting");
        List<LocalDateTime> out = new ArrayList<>();
        for (ZonedDateTime t = first; !t.toLocalDate().isAfter(until); t = "WEEKLY".equals(repeat) ? t.plusWeeks(1) : t.plusDays(1)) {
            DayOfWeek d = t.getDayOfWeek();
            if ("WEEKDAYS".equals(repeat) && (d == DayOfWeek.SATURDAY || d == DayOfWeek.SUNDAY)) continue;
            out.add(t.withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime());
            if (out.size() > 120) throw bad("COLLAB_TOO_MANY", "At most 120 occurrences — choose an earlier end date");
        }
        if (out.isEmpty()) throw bad("COLLAB_BAD_DATE", "No meeting falls in that range");
        return out;
    }

    /** "This and following": move every later, still-scheduled occurrence by the same amount, with the same title and length. */
    private int applyToFollowing(Caller c, CollabMeeting m, LocalDateTime oldStart) {
        Duration shift = Duration.between(oldStart, m.getStartsAt());
        Duration length = m.getEndsAt() == null ? null : Duration.between(m.getStartsAt(), m.getEndsAt());
        int n = 0;
        for (CollabMeeting x : meetingRepository.findByTenantIdAndSeriesRefAndIsDeletedFalse(c.tenantId(), m.getSeriesRef())) {
            if (x.getId().equals(m.getId()) || !x.getStartsAt().isAfter(oldStart) || !CollabMeeting.SCHEDULED.equals(x.getStatus())) continue;
            LocalDateTime s = x.getStartsAt().plus(shift);
            x.setStartsAt(s);
            x.setEndsAt(length == null ? null : s.plus(length));
            x.setTitle(m.getTitle());
            x.setKind(m.getKind());
            x.setTimeZone(m.getTimeZone());
            x.setReminderSentAt(null);
            x.setUpdatedBy(c.userId());
            meetingRepository.save(x);
            n++;
        }
        return n;
    }

    // ══════════════════════ RSVP & CALENDAR ══════════════════════════════════

    /** Accept, maybe or decline. The organiser hears about declines and maybes. */
    @Transactional
    public Map<String, Object> respond(Long meetingId, Object response) {
        Caller c = access.caller();
        CollabMeeting m = requireVisible(c, meetingId);
        String r = response == null ? "" : response.toString().trim().toUpperCase();
        if (!Set.of("ACCEPTED", "TENTATIVE", "DECLINED").contains(r)) {
            throw bad("COLLAB_BAD_RESPONSE", "Answer ACCEPTED, TENTATIVE or DECLINED");
        }
        CollabMeetingAttendee a = attendeeRepository.findByMeetingIdAndUserId(m.getId(), c.userId())
                .orElseThrow(() -> bad("COLLAB_NOT_INVITED", "You are not on this meeting's invite list"));
        boolean changed = !r.equals(a.getResponse());
        a.setResponse(r);
        a.setRespondedAt(LocalDateTime.now());
        attendeeRepository.save(a);
        if (changed && !"ACCEPTED".equals(r) && m.getOrganizerId() != null && !m.getOrganizerId().equals(c.userId())) {
            String who = name(userRepository.findById(c.userId()).orElse(null));
            notifyAttendees(m, List.of(m.getOrganizerId()), c.userId(),
                    who + ("DECLINED".equals(r) ? " declined " : " might attend ") + "\"" + m.getTitle() + "\" on " + when(m));
        }
        return get(m.getId());
    }

    /** The meeting as an .ics file, for "Add to calendar". */
    @Transactional(readOnly = true)
    public String icsFor(Long meetingId) {
        Caller c = access.caller();
        CollabMeeting m = requireVisible(c, meetingId);
        List<CollabMeetingAttendee> att = attendeeRepository.findByMeetingId(m.getId());
        Set<Long> ids = att.stream().map(CollabMeetingAttendee::getUserId).collect(Collectors.toCollection(HashSet::new));
        ids.add(m.getOrganizerId());
        return ics(m, null, CollabMeeting.CANCELLED.equals(m.getStatus()), null, false, att, users(ids), false);
    }

    private String joinUrlFor(CollabMeeting m) {
        String base = appBaseUrl.replaceAll("/+$", "");
        if (EMBEDDED.equals(m.getProvider())) return base + "/collaboration/meetings/" + m.getId() + "?join=1";
        return m.getJoinUrl() != null ? m.getJoinUrl() : base + "/collaboration/meetings/" + m.getId();
    }

    /**
     * Email every invitee a calendar invitation (.ics) — so the meeting is in
     * Outlook or Google Calendar, where external auditors actually live.
     * rule = the series' "WEEKDAYS|2026-12-31" to send the whole series;
     * recurrenceOf = which occurrence of an emailed series this changes.
     * Best-effort: a mail problem never fails the save.
     */
    void emailInvites(CollabMeeting m, String rule, boolean cancel, LocalDateTime recurrenceOf, boolean thisAndFuture) {
        if (isCall(m)) return;
        try {
            List<CollabMeetingAttendee> att = attendeeRepository.findByMeetingId(m.getId());
            if (att.isEmpty() || att.size() > 60) return;
            Set<Long> ids = att.stream().map(CollabMeetingAttendee::getUserId).collect(Collectors.toCollection(HashSet::new));
            ids.add(m.getOrganizerId());
            Map<Long, User> users = users(ids);
            String ics = ics(m, rule, cancel, recurrenceOf, thisAndFuture, att, users, true);
            String url = joinUrlFor(m);
            for (CollabMeetingAttendee a : att) {
                User u = users.get(a.getUserId());
                if (u == null || u.getEmail() == null || u.getEmail().isBlank()) continue;
                // Each person's email says the time on THEIR clock; the attached
                // invitation carries the exact moment, which calendars convert.
                String when = when(m, zones.forUser(u.getId()));
                String subject = (cancel ? "Cancelled: " : "Invitation: ") + m.getTitle() + " — " + when;
            String html = "<div style=\"font-family:Arial,sans-serif;font-size:14px;color:#1f2937\">"
                    + "<p style=\"font-size:16px;font-weight:600;margin:0 0 6px\">" + html(m.getTitle()) + "</p>"
                    + "<p style=\"margin:0 0 12px;color:#4b5563\">" + html(when)
                    + (rule != null && !cancel ? " · " + html(ruleLabel(rule)) : "") + "</p>"
                    + (cancel ? "<p>This meeting was cancelled.</p>"
                              : "<p><a href=\"" + html(url) + "\" style=\"display:inline-block;padding:8px 14px;background:#4f46e5;color:#fff;border-radius:6px;text-decoration:none\">"
                                + (EMBEDDED.equals(m.getProvider()) ? "Open in KashiGuard" : "Join") + "</a></p>")
                    + "<p style=\"color:#6b7280;font-size:12px\">Organised by " + html(name(users.get(m.getOrganizerId())))
                    + ". The attached invitation adds it to your calendar.</p></div>";
                emailSender.sendMailWithAttachment(u.getEmail(), subject, html, "text/html",
                        new jakarta.mail.util.ByteArrayDataSource(ics.getBytes(StandardCharsets.UTF_8),
                                "text/calendar; charset=UTF-8; method=" + (cancel ? "CANCEL" : "REQUEST")),
                        cancel ? "cancel.ics" : "invite.ics");
            }
        } catch (Exception e) {
            log.warn("[COLLAB] Calendar invite email failed (non-fatal) | meeting={} | {}", m.getId(), e.getMessage());
        }
    }

    /**
     * A VTIMEZONE block for a zone, from Java's own zone rules: one STANDARD
     * part for a zone without daylight saving (India), or a STANDARD and a
     * DAYLIGHT part with their yearly rules (Europe, the US, Australia).
     */
    static List<String> vtimezone(ZoneId zone) {
        java.time.zone.ZoneRules rules = zone.getRules();
        List<String> out = new ArrayList<>();
        out.add("BEGIN:VTIMEZONE");
        out.add("TZID:" + zone.getId());
        List<java.time.zone.ZoneOffsetTransitionRule> tr = rules.getTransitionRules();
        if (tr.isEmpty()) {
            String off = icsOffset(rules.getOffset(java.time.Instant.now()));
            out.add("BEGIN:STANDARD");
            out.add("DTSTART:19700101T000000");
            out.add("TZOFFSETFROM:" + off);
            out.add("TZOFFSETTO:" + off);
            out.add("END:STANDARD");
        } else {
            int year = LocalDate.now().getYear();
            for (java.time.zone.ZoneOffsetTransitionRule r : tr) {
                java.time.zone.ZoneOffsetTransition t = r.createTransition(year);
                boolean daylight = t.getOffsetAfter().getTotalSeconds() > r.getStandardOffset().getTotalSeconds();
                String part = daylight ? "DAYLIGHT" : "STANDARD";
                String by;
                if (r.getDayOfWeek() == null) {
                    by = "BYMONTHDAY=" + r.getDayOfMonthIndicator();
                } else {
                    String dow = r.getDayOfWeek().name().substring(0, 2);
                    int ind = r.getDayOfMonthIndicator();
                    // Java writes "last Sunday" as "the Sunday on or after the
                    // 25th" (of a 31-day month): any start within the final
                    // week is the LAST one (-1), not the fourth.
                    boolean last = ind < 0 || ind + 6 >= r.getMonth().maxLength();
                    by = "BYDAY=" + (last ? "-1" : String.valueOf((ind + 6) / 7)) + dow;
                }
                out.add("BEGIN:" + part);
                out.add("DTSTART:" + t.getDateTimeBefore().format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")));
                out.add("TZOFFSETFROM:" + icsOffset(t.getOffsetBefore()));
                out.add("TZOFFSETTO:" + icsOffset(t.getOffsetAfter()));
                out.add("RRULE:FREQ=YEARLY;BYMONTH=" + r.getMonth().getValue() + ";" + by);
                out.add("END:" + part);
            }
        }
        out.add("END:VTIMEZONE");
        return out;
    }

    /** "+0530", "-0500" — the offset format calendar files use. */
    private static String icsOffset(ZoneOffset o) {
        int secs = o.getTotalSeconds();
        int abs = Math.abs(secs);
        return (secs < 0 ? "-" : "+") + String.format("%02d%02d", abs / 3600, (abs % 3600) / 60);
    }

    private String ics(CollabMeeting m, String rule, boolean cancel, LocalDateTime recurrenceOf, boolean thisAndFuture,
                       List<CollabMeetingAttendee> att, Map<Long, User> users, boolean method) {
        DateTimeFormatter utc = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
        java.util.function.Function<LocalDateTime, String> z = t ->
                t.atZone(ZoneId.systemDefault()).withZoneSameInstant(ZoneOffset.UTC).format(utc);
        LocalDateTime end = m.getEndsAt() != null ? m.getEndsAt() : m.getStartsAt().plusHours(1);
        String uid = m.getSeriesRef() != null ? "kashi-series-" + m.getSeriesRef() + "@kashiguard"
                                              : "kashi-meeting-" + m.getTenantId() + "-" + m.getId() + "@kashiguard";
        StringBuilder b = new StringBuilder();
        java.util.function.Consumer<String> line = s -> b.append(fold(s)).append("\r\n");
        // A repeating series is written in the meeting's own zone (TZID), with
        // that zone's rules attached (VTIMEZONE — Outlook needs them). In UTC,
        // calendars pin each occurrence to the same UTC moment, so a weekly
        // 10:00 New York meeting drifts to 09:00 or 11:00 across a daylight-
        // saving change. A single meeting is one exact moment: UTC is right.
        boolean zoned = m.getSeriesRef() != null;
        ZoneId mz = zoneOf(m);
        DateTimeFormatter wall = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");
        java.util.function.Function<LocalDateTime, String> local = t ->
                t.atZone(ZoneId.systemDefault()).withZoneSameInstant(mz).format(wall);
        line.accept("BEGIN:VCALENDAR");
        line.accept("VERSION:2.0");
        line.accept("PRODID:-//KashiGuard//Meetings//EN");
        line.accept("CALSCALE:GREGORIAN");
        if (method) line.accept("METHOD:" + (cancel ? "CANCEL" : "REQUEST"));
        if (zoned) vtimezone(mz).forEach(line);
        line.accept("BEGIN:VEVENT");
        line.accept("UID:" + uid);
        line.accept("SEQUENCE:" + (int) (System.currentTimeMillis() / 60000L % Integer.MAX_VALUE));
        line.accept("DTSTAMP:" + z.apply(LocalDateTime.now()));
        if (recurrenceOf != null && m.getSeriesRef() != null) {
            line.accept("RECURRENCE-ID" + (zoned ? ";TZID=" + mz.getId() : "") + (thisAndFuture ? ";RANGE=THISANDFUTURE" : "")
                    + ":" + (zoned ? local.apply(recurrenceOf) : z.apply(recurrenceOf)));
        }
        if (zoned) {
            line.accept("DTSTART;TZID=" + mz.getId() + ":" + local.apply(m.getStartsAt()));
            line.accept("DTEND;TZID=" + mz.getId() + ":" + local.apply(end));
        } else {
            line.accept("DTSTART:" + z.apply(m.getStartsAt()));
            line.accept("DTEND:" + z.apply(end));
        }
        if (rule != null && recurrenceOf == null) {
            String[] p = rule.split("\\|");
            String freq = switch (p[0]) {
                case "DAILY" -> "FREQ=DAILY";
                case "WEEKDAYS" -> "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR";
                default -> "FREQ=WEEKLY";
            };
            if (p.length > 1) {
                LocalDateTime untilEnd = LocalDate.parse(p[1]).atTime(23, 59, 59)
                        .atZone(zoneOf(m)).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
                freq += ";UNTIL=" + z.apply(untilEnd);
            }
            line.accept("RRULE:" + freq);
        }
        line.accept("SUMMARY:" + icsText(m.getTitle()));
        String url = joinUrlFor(m);
        StringBuilder desc = new StringBuilder("Join: ").append(url);
        List<Object> agenda = readList(m.getAgendaJson());
        if (!agenda.isEmpty()) {
            desc.append("\n\nAgenda:");
            for (Object a : agenda) {
                Object t = a instanceof Map<?, ?> mm ? (mm.get("text") != null ? mm.get("text") : mm.get("title")) : a;
                if (t != null) desc.append("\n- ").append(t);
            }
        }
        line.accept("DESCRIPTION:" + icsText(desc.toString()));
        line.accept("LOCATION:" + icsText(EMBEDDED.equals(m.getProvider()) ? "KashiGuard call" : url));
        line.accept("URL:" + url);
        User org = users.get(m.getOrganizerId());
        if (org != null && org.getEmail() != null) line.accept("ORGANIZER;CN=" + icsParam(name(org)) + ":mailto:" + org.getEmail());
        for (CollabMeetingAttendee a : att) {
            User u = users.get(a.getUserId());
            if (u == null || u.getEmail() == null || u.getEmail().isBlank()) continue;
            String part = a.getResponse() == null ? "NEEDS-ACTION" : a.getResponse();
            line.accept("ATTENDEE;CN=" + icsParam(name(u)) + ";ROLE=REQ-PARTICIPANT;PARTSTAT=" + part + ";RSVP=TRUE:mailto:" + u.getEmail());
        }
        line.accept("STATUS:" + (cancel ? "CANCELLED" : "CONFIRMED"));
        line.accept("BEGIN:VALARM");
        line.accept("TRIGGER:-PT10M");
        line.accept("ACTION:DISPLAY");
        line.accept("DESCRIPTION:" + icsText(m.getTitle()));
        line.accept("END:VALARM");
        line.accept("END:VEVENT");
        line.accept("END:VCALENDAR");
        return b.toString();
    }

    static String ruleLabel(String rule) {
        String[] p = rule.split("\\|");
        String base = switch (p[0]) { case "DAILY" -> "every day"; case "WEEKDAYS" -> "every weekday"; default -> "every week"; };
        return p.length > 1 ? base + " until " + LocalDate.parse(p[1]).format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)) : base;
    }

    private static String icsText(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\r", "").replace("\n", "\\n");
    }

    private static String icsParam(String s) {
        return "\"" + (s == null ? "" : s.replace("\"", "'")) + "\"";
    }

    /** RFC 5545 line folding: no line longer than 75 octets. */
    private static String fold(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 75) return s;
        StringBuilder out = new StringBuilder();
        int len = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int n = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (len + n > (out.length() == len ? 75 : 74)) { out.append("\r\n "); len = 0; }
            out.appendCodePoint(cp);
            len += n;
            i += Character.charCount(cp);
        }
        return out.toString();
    }

    private static String html(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static Boolean bool(Object o) {
        return o == null || o.toString().isBlank() ? null : Boolean.valueOf(o.toString().trim());
    }

    private static String kind(Object o, boolean internal) {
        String k = o == null || o.toString().isBlank() ? (internal ? "INTERNAL" : "OTHER") : o.toString().trim().toUpperCase();
        if (!KINDS.contains(k)) throw bad("COLLAB_BAD_KIND", "Unknown meeting kind: " + o);
        return k;
    }

    private static String provider(Object o) {
        String p = o == null || o.toString().isBlank() ? "NONE" : o.toString().trim().toUpperCase();
        if (!PROVIDERS.contains(p)) throw bad("COLLAB_BAD_PROVIDER", "Unknown provider: " + o);
        return p;
    }

    /** Only http(s) links — a join link is opened in a new tab. */
    private static String url(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        String u = o.toString().trim();
        if (!u.matches("(?i)^https?://\\S+$") || u.length() > 1000) {
            throw bad("COLLAB_BAD_URL", "The join link must start with https://");
        }
        return u;
    }

    static LocalDateTime dateTime(Object o, boolean required) {
        if (o == null || o.toString().isBlank()) {
            if (required) throw bad("COLLAB_TIME_REQUIRED", "A meeting needs a start time");
            return null;
        }
        String s = o.toString().trim();
        try {
            // A string carrying an offset ("...Z" or "...+05:30") is a real
            // MOMENT, not a wall clock, so convert it into this server's own
            // wall clock — which is what starts_at/ends_at store.
            //
            // The meeting form now sends this. It used to post the browser's
            // bare wall clock, which the old code below parsed verbatim: pick
            // 2pm in Delhi and the server stored 2pm in ITS zone, so the meeting
            // was really at 19:30 IST. Invisible, because reading it back
            // ignored zones in the same direction — but the reminder scheduler
            // did not, which is why "starting soon" fired at the wrong time.
            if (s.endsWith("Z") || s.matches(".*[+-]\\d{2}:\\d{2}$")) {
                return OffsetDateTime.parse(s).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
            }
            // No offset: unchanged from before, treated as this server's wall
            // clock. Keeps every other caller and any older client working.
            if (s.length() == 16) s = s + ":00";
            return LocalDateTime.parse(s.length() > 19 ? s.substring(0, 19) : s);
        } catch (RuntimeException e) {
            throw bad("COLLAB_BAD_TIME", "Times must be YYYY-MM-DDTHH:MM: " + o);
        }
    }

    private static List<Long> ids(Object raw) {
        List<Long> out = new ArrayList<>();
        if (raw instanceof Collection<?> list) {
            for (Object o : list) { Long v = longOrNull(o); if (v != null) out.add(v); }
        }
        return out;
    }

    private static String required(Object o, String msg) {
        String s = str(o);
        if (s == null || s.isBlank()) throw bad("COLLAB_REQUIRED", msg);
        return s.trim();
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }

    private static Long longOrNull(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        try { return Long.parseLong(o.toString().trim()); }
        catch (NumberFormatException e) { throw bad("COLLAB_BAD_ID", "Not an id: " + o); }
    }

    private static BusinessException bad(String code, String msg) { return new BusinessException(code, msg); }
}