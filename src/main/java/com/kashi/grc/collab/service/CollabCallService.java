package com.kashi.grc.collab.service;

import com.kashi.grc.collab.domain.CollabMeeting;
import com.kashi.grc.collab.domain.CollabMeetingAttendee;
import com.kashi.grc.collab.domain.CollabRoom;
import com.kashi.grc.collab.domain.CollabRoomMember;
import com.kashi.grc.collab.domain.CollabWorkspace;
import com.kashi.grc.collab.repository.CollabMeetingAttendeeRepository;
import com.kashi.grc.collab.repository.CollabMeetingRepository;
import com.kashi.grc.collab.repository.CollabRoomMemberRepository;
import com.kashi.grc.collab.repository.CollabRoomRepository;
import com.kashi.grc.collab.repository.CollabWorkspaceRepository;
import com.kashi.grc.collab.service.CollabAccessService.Caller;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.exception.ResourceNotFoundException;
import com.kashi.grc.notification.service.NotificationService;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.usermanagement.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Comparator;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * In-app calls — phase 4. Three ways in, one rule: a join token is issued only
 * to someone the server has just checked may be in that call.
 *
 *   MEETING CALL   a meeting with provider EMBEDDED. Join: its attendees, and
 *                  whoever runs it. Joining marks the caller as attended.
 *   CALL NOW       an instant meeting (kind CALL, provider EMBEDDED, now → +1h)
 *                  with the chosen people, who are notified to join — it keeps
 *                  a record like any meeting (minutes, follow-ups, files).
 *                  Needs collab:meeting:manage.
 *   STANDING ROOM  always open (CollabRoom). Join: its members. Create:
 *                  collab:meeting:manage. Change members / archive: whoever
 *                  created it, or a manager of its workspace. Internal rooms
 *                  are for the organisation's own staff only.
 *
 * Who can be in a room or a call follows the meeting rules
 * (CollabMeetingService.eligibleAttendees): workspace members — the firm's
 * people only where they belong — or, internally, HOME staff.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollabCallService {

    private final CollabAccessService             access;
    private final CollabMeetingService            meetingService;
    private final CollabMeetingAttendeeRepository attendeeRepository;
    private final CollabMeetingRepository         meetingRepository;
    private final CollabRoomRepository            roomRepository;
    private final CollabRoomMemberRepository      roomMemberRepository;
    private final CollabWorkspaceRepository       workspaceRepository;
    private final UserRepository                  userRepository;
    private final NotificationService             notificationService;
    private final LiveKitService                  liveKit;

    // ══════════════════════ OPTIONS ══════════════════════════════════════════

    public Map<String, Object> options() {
        Caller c = access.caller();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", liveKit.enabled());
        // Calling is for anyone who can see where the call happens (a chat, a
        // workspace) — not only for people who may schedule meetings.
        out.put("canStart", liveKit.enabled() && (!c.guest() || c.holds(CollabMeetingService.PERM_MEETING)));
        return out;
    }

    // ══════════════════════ MEETING CALLS ════════════════════════════════════

    @Transactional
    public Map<String, Object> joinMeeting(Long meetingId) {
        requireEnabled();
        Caller c = access.caller();
        CollabMeeting m = meetingService.requireVisible(c, meetingId);
        if (!CollabMeetingService.EMBEDDED.equals(m.getProvider())) {
            throw bad("COLLAB_NOT_IN_APP", "This meeting uses an outside link, not an in-app call");
        }
        if (CollabMeeting.CANCELLED.equals(m.getStatus())) throw bad("COLLAB_CANCELLED", "This meeting was cancelled");
        CollabMeetingAttendee me = attendeeRepository.findByMeetingIdAndUserId(m.getId(), c.userId()).orElse(null);
        boolean roomMember = meetingService.isRoomMember(c, m);
        if (me == null && !roomMember && !meetingService.canRun(c, m)) {
            throw new BusinessException("COLLAB_NOT_INVITED", "Only people invited to this meeting can join the call", HttpStatus.FORBIDDEN);
        }
        if (CollabMeetingService.isCall(m) && CollabMeetingService.callEnded(m, LocalDateTime.now())) {
            // "Call back" / "Rejoin" on a call that has ended starts a NEW call
            // with the same people, rung like any call. Reopening the old one
            // mixed two calls into one record: its length, who came — and the
            // first call's attendance made an unanswered callback look
            // answered, so no "missed call" was ever sent for it. Each call is
            // now its own entry. The browser follows the new meeting id.
            if (m.getRoomId() == null) return callAgain(c, m);
            m.setEndsAt(null);                 // a room's drop-in: picked up again, nobody is rung
            meetingRepository.save(m);
        }
        markAttended(m, c.userId());
        String room = m.getRoomRef() != null ? m.getRoomRef() : CollabMeetingService.roomRef(m);
        log.info("[COLLAB] Call join | meeting={} | user={}", m.getId(), c.userId());
        Map<String, Object> out = grant(c, room, m.getTitle());
        out.put("meetingId", m.getId());
        return out;
    }

    /** A new call to the people of an ended one — "Call back", "Rejoin". */
    private Map<String, Object> callAgain(Caller c, CollabMeeting old) {
        List<Long> others = attendeeRepository.findByMeetingId(old.getId()).stream()
                .map(CollabMeetingAttendee::getUserId).filter(u -> !u.equals(c.userId())).distinct().toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workspaceId", old.getWorkspaceId());
        body.put("programmeId", old.getProgrammeId());
        // "Call · <name>" names whoever calls, so a callback is named after its caller.
        body.put("title", old.getTitle() != null && old.getTitle().startsWith("Call · ") ? "" : old.getTitle());
        body.put("timeZone", old.getTimeZone());
        body.put("attendeeUserIds", others);
        log.info("[COLLAB] Call again | from={} | user={} | people={}", old.getId(), c.userId(), others.size());
        return callNow(body);
    }

    /**
     * Start a call now — from Meetings, a workspace or a chat. Anyone who can
     * see where the call happens may start one (the meeting permission is for
     * SCHEDULING). It is open-ended: it ends when the last person leaves
     * (CollabReminderScheduler stamps the end), not after a guessed hour.
     */
    @Transactional
    public Map<String, Object> callNow(Map<String, Object> body) {
        requireEnabled();
        Caller c = access.caller();
        Long wsId = longOrNull(body.get("workspaceId"));
        if (wsId != null) {
            CollabWorkspace ws = access.requireVisible(c, wsId);
            if (!CollabWorkspace.ACTIVE.equals(ws.getStatus())) throw bad("COLLAB_ARCHIVED", "This workspace is archived");
        } else if (c.guest()) {
            throw new BusinessException("COLLAB_INTERNAL_ONLY", "Calls outside a workspace are for the organisation's own staff", HttpStatus.FORBIDDEN);
        }
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MINUTES);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("workspaceId", wsId);
        m.put("programmeId", wsId == null ? null : body.get("programmeId"));
        String title = body.get("title") == null ? "" : body.get("title").toString().trim();
        m.put("title", title.isEmpty() ? "Call · " + name(userRepository.findById(c.userId()).orElse(null)) : title);
        m.put("kind", "CALL");
        m.put("provider", CollabMeetingService.EMBEDDED);
        m.put("startsAt", now.toString());
        m.put("timeZone", body.get("timeZone"));
        m.put("attendeeUserIds", body.get("attendeeUserIds"));
        CollabMeeting meeting = meetingService.createCore(c, m, null, null, null, null, null);   // checks who may be invited
        Map<String, Object> out = new LinkedHashMap<>(joinMeeting(meeting.getId()));
        out.put("meetingId", meeting.getId());
        return out;
    }

    // ══════════════════════ STANDING ROOMS ═══════════════════════════════════

    @Transactional(readOnly = true)
    public Map<String, Object> rooms() {
        Caller c = access.caller();
        Set<Long> mine = roomMemberRepository.findByTenantIdAndUserId(c.tenantId(), c.userId()).stream()
                .map(CollabRoomMember::getRoomId).collect(Collectors.toSet());
        List<CollabRoom> rooms = mine.isEmpty() ? List.of()
                : roomRepository.findByTenantIdAndIdInAndIsDeletedFalse(c.tenantId(), mine).stream()
                  .filter(r -> !r.isArchived())
                  .filter(r -> canSee(c, r))
                  .sorted((a, b) -> a.getName().compareToIgnoreCase(b.getName()))
                  .toList();
        List<Map<String, Object>> list = roomMaps(c, rooms, null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", liveKit.enabled());
        // Workspace rooms: any owner or MEMBER of that workspace. Rooms outside
        // a workspace still need collab:meeting:manage.
        List<Long> canCreateIn = access.visibleWorkspaces(c).stream()
                .filter(ws -> access.canContribute(c, ws) || c.holds(CollabMeetingService.PERM_MEETING))
                .map(CollabWorkspace::getId).toList();
        out.put("canCreate", liveKit.enabled() && (c.holds(CollabMeetingService.PERM_MEETING) || !canCreateIn.isEmpty()));
        out.put("canCreateInternal", liveKit.enabled() && c.holds(CollabMeetingService.PERM_MEETING) && !c.guest());
        out.put("canCreateIn", canCreateIn);
        out.put("rooms", list);
        return out;
    }

    /**
     * The card for each room: members, who is in it now, its schedule and
     * next date. inRoom: the room's meetings when the caller already has them
     * (the room page), so they are not read twice; null = read here.
     */
    private List<Map<String, Object>> roomMaps(Caller c, List<CollabRoom> rooms, List<CollabMeeting> inRoomGiven) {
        Map<String, List<Long>> live = liveKit.participants(rooms.stream().map(CollabRoom::getRoomRef).filter(Objects::nonNull).toList());
        List<Map<String, Object>> list = new ArrayList<>();
        Map<Long, List<CollabRoomMember>> members = roomMemberRepository.findByRoomIdIn(rooms.stream().map(CollabRoom::getId).toList())
                .stream().collect(Collectors.groupingBy(CollabRoomMember::getRoomId));
        Set<Long> userIds = new java.util.HashSet<>();
        members.values().forEach(l -> l.forEach(x -> userIds.add(x.getUserId())));
        Map<Long, User> users = new HashMap<>();
        if (!userIds.isEmpty()) userRepository.findAllById(userIds).forEach(u -> users.put(u.getId(), u));
        Map<Long, String> wsNames = new HashMap<>();
        workspaceRepository.findAllById(rooms.stream().map(CollabRoom::getWorkspaceId).filter(Objects::nonNull).collect(Collectors.toSet()))
                .forEach(w -> wsNames.put(w.getId(), w.getName()));
        for (CollabRoom r : rooms) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", r.getId());
            x.put("name", r.getName());
            x.put("description", r.getDescription());
            x.put("workspaceId", r.getWorkspaceId());
            x.put("workspaceName", r.getWorkspaceId() == null ? null : wsNames.get(r.getWorkspaceId()));
            x.put("members", members.getOrDefault(r.getId(), List.of()).stream().map(mm -> {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("userId", mm.getUserId());
                p.put("name", name(users.get(mm.getUserId())));
                return p;
            }).toList());
            List<Long> in = r.getRoomRef() == null ? null : live.get(r.getRoomRef());
            // People, not names: two members called "Priya" are still two people.
            x.put("live", in == null ? null : in.stream().map(uid -> {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("userId", uid);
                p.put("name", name(users.containsKey(uid) ? users.get(uid) : userRepository.findById(uid).orElse(null)));
                return p;
            }).toList());
            List<CollabMeeting> inRoom = inRoomGiven != null ? inRoomGiven
                    : meetingRepository.findByRoomIdAndIsDeletedFalseOrderByStartsAtDesc(r.getId());
            x.put("schedule", schedule(r, inRoom));
            x.put("next", next(inRoom));
            x.put("canManage", canManage(c, r));
            list.add(x);
        }
        return list;
    }

    @Transactional
    public Map<String, Object> createRoom(Map<String, Object> body) {
        requireEnabled();
        Caller c = access.caller();
        Long wsId = longOrNull(body.get("workspaceId"));
        if (wsId != null) {
            CollabWorkspace ws = access.requireVisible(c, wsId);
            if (!CollabWorkspace.ACTIVE.equals(ws.getStatus())) throw bad("COLLAB_ARCHIVED", "This workspace is archived");
            if (!access.canContribute(c, ws) && !c.holds(CollabMeetingService.PERM_MEETING)) {
                throw new BusinessException("COLLAB_NOT_CONTRIBUTOR",
                        "Only members of this workspace can create rooms in it", HttpStatus.FORBIDDEN);
            }
        } else {
            access.requirePermission(c, CollabMeetingService.PERM_MEETING);
        }
        if (wsId == null && c.guest()) {
            throw new BusinessException("COLLAB_INTERNAL_ONLY", "Rooms outside a workspace are for the organisation's own staff", HttpStatus.FORBIDDEN);
        }
        CollabRoom r = CollabRoom.builder()
                .workspaceId(wsId)
                .name(required(body.get("name"), "A room needs a name"))
                .description(trim(body.get("description"), 1000))
                .build();
        r.setTenantId(c.tenantId());
        r.setCreatedBy(c.userId());
        roomRepository.save(r);
        r.setRoomRef("kashi-t" + c.tenantId() + "-r" + r.getId());
        roomRepository.save(r);
        Set<Long> members = new LinkedHashSet<>(ids(body.get("memberUserIds")));
        members.add(c.userId());
        setMembers(c, r, members);
        return roomMap(c, r);
    }

    @Transactional
    public Map<String, Object> updateRoom(Long roomId, Map<String, Object> body) {
        Caller c = access.caller();
        CollabRoom r = requireRoom(c, roomId);
        if (!canManage(c, r)) {
            throw new BusinessException("COLLAB_ROOM_DENIED", "Only whoever created the room, or a workspace owner, can change it", HttpStatus.FORBIDDEN);
        }
        if (body.containsKey("name")) r.setName(required(body.get("name"), "A room needs a name"));
        if (body.containsKey("description")) r.setDescription(trim(body.get("description"), 1000));
        boolean archiving = false;
        if (body.containsKey("archived")) {
            boolean a = Boolean.parseBoolean(String.valueOf(body.get("archived")));
            archiving = a && !r.isArchived();
            r.setArchived(a);
        }
        r.setUpdatedBy(c.userId());
        roomRepository.save(r);
        // An archived room leaves every list, so its schedule must go with it:
        // otherwise "<room> room" meetings keep turning up in everyone's agenda
        // with no room to open, edit or stop. What already happened stays.
        if (archiving) clearSchedule(c, r);
        if (body.containsKey("memberUserIds")) {
            Set<Long> members = new LinkedHashSet<>(ids(body.get("memberUserIds")));
            members.add(r.getCreatedBy());
            setMembers(c, r, members);
        }
        return roomMap(c, r);
    }

    /**
     * Join a room. Every call in a room leaves a record:
     *   1. a meeting scheduled in the room that is on now (15 min before its
     *      start until its end) — you join that meeting;
     *   2. otherwise a drop-in session already running (people are in the room)
     *      — you join that session;
     *   3. otherwise a new drop-in session is created (status Held, titled
     *      "Room · date"), so minutes, decisions and follow-ups have a home.
     * Either way you are recorded as attending.
     */
    @Transactional
    public Map<String, Object> joinRoom(Long roomId) {
        requireEnabled();
        Caller c = access.caller();
        CollabRoom r = requireRoom(c, roomId);
        if (r.isArchived()) throw bad("COLLAB_ROOM_ARCHIVED", "This room is archived");
        if (roomMemberRepository.findByRoomIdAndUserId(r.getId(), c.userId()).isEmpty()) {
            throw new BusinessException("COLLAB_NOT_MEMBER", "Only the room's members can join it", HttpStatus.FORBIDDEN);
        }
        return joinRoomSession(c, r);
    }

    /**
     * The join itself, after the caller's right to be in the room is settled —
     * by membership (joinRoom) or by a call link that colleagues of the same
     * organisation may use (CollabCallLinkService). They attend the session;
     * they do not become members of the room.
     */
    @Transactional
    Map<String, Object> joinRoomSession(Caller c, CollabRoom r) {
        requireEnabled();
        if (r.isArchived()) throw bad("COLLAB_ROOM_ARCHIVED", "This room is archived");
        CollabMeeting session = currentSession(r);
        if (session == null) {
            LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MINUTES);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("workspaceId", r.getWorkspaceId());
            body.put("title", r.getName() + " · " + now.atZone(ZoneId.systemDefault()).withZoneSameInstant(meetingService.zoneOfTenant(r.getTenantId()))
                    .format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy")));
            body.put("kind", "CALL");
            body.put("provider", CollabMeetingService.EMBEDDED);
            body.put("startsAt", now.toString());
            body.put("attendeeUserIds", List.of(c.userId()));
            session = meetingService.createCore(c, body, r.getId(), r.getRoomRef(), null, "", CollabMeeting.HELD);
        }
        if (CollabMeetingService.isCall(session) && session.getEndsAt() != null) {
            session.setEndsAt(null);           // today's session, picked up again
            meetingRepository.save(session);
        }
        markAttended(session, c.userId());
        log.info("[COLLAB] Room join | room={} | session={} | user={}", r.getId(), session.getId(), c.userId());
        Map<String, Object> out = grant(c, r.getRoomRef(), r.getName());
        out.put("meetingId", session.getId());
        return out;
    }

    /** The meeting a join should attach to, or null to start a new drop-in session. */
    CollabMeeting currentSession(CollabRoom r) {
        LocalDateTime now = LocalDateTime.now();
        List<CollabMeeting> ms = meetingRepository.findByRoomIdAndIsDeletedFalseOrderByStartsAtDesc(r.getId());
        for (CollabMeeting m : ms) {
            if (!CollabMeeting.SCHEDULED.equals(m.getStatus())) continue;
            LocalDateTime end = m.getEndsAt() != null ? m.getEndsAt() : m.getStartsAt().plusHours(2);
            if (!m.getStartsAt().isAfter(now.plusMinutes(15)) && !end.isBefore(now)) return m;
        }
        // Otherwise today's drop-in session, if there is one. ONE record per room
        // per day: dropping in three times on a Tuesday is one "Room · 1 Dec"
        // session with its notes, not three near-empty meetings.
        // "Today" where the room's organisation is — not on the server's UTC
        // clock, which in India turned at 05:30 in the morning.
        ZoneId zone = meetingService.zoneOfTenant(r.getTenantId());
        LocalDate today = now.atZone(ZoneId.systemDefault()).withZoneSameInstant(zone).toLocalDate();
        return ms.stream()
                .filter(m -> CollabMeetingService.isCall(m) && m.getSeriesRef() == null && !CollabMeeting.CANCELLED.equals(m.getStatus()))
                .filter(m -> m.getStartsAt().atZone(ZoneId.systemDefault()).withZoneSameInstant(zone).toLocalDate().equals(today))
                .findFirst().orElse(null);
    }

    /**
     * "Decline" on the ringing card. The caller used to keep waiting — Decline
     * only closed the card on the callee's own screen. Now the answer is
     * recorded (DECLINED, so no "missed call" follows) and the people who rang
     * — the organiser, and anyone already in the call — are told at once.
     */
    @Transactional
    public Map<String, Object> decline(Long meetingId) {
        Caller c = access.caller();
        CollabMeeting m = meetingService.requireVisible(c, meetingId);
        CollabMeetingAttendee a = attendeeRepository.findByMeetingIdAndUserId(m.getId(), c.userId())
                .orElseThrow(() -> new BusinessException("COLLAB_NOT_INVITED", "You were not called to this", HttpStatus.FORBIDDEN));
        if (!Boolean.TRUE.equals(a.getAttended())) {
            a.setResponse("DECLINED");
            a.setRespondedAt(LocalDateTime.now());
            attendeeRepository.save(a);
        }
        Set<Long> tell = new LinkedHashSet<>();
        tell.add(m.getOrganizerId());
        if (liveKit.enabled()) {
            String ref = CollabMeetingService.callRef(m);
            tell.addAll(liveKit.participants(List.of(ref)).getOrDefault(ref, List.of()));
        }
        tell.remove(c.userId());
        String msg = name(userRepository.findById(c.userId()).orElse(null)) + " declined the call: \"" + m.getTitle() + "\"";
        for (Long u : tell) {
            try {
                notificationService.send(u, CollabMeetingService.CALL_DECLINED, msg, "COLLAB_MEETING", m.getId());
            } catch (RuntimeException e) {
                log.warn("[COLLAB] Decline notification failed (non-fatal) | user={} | {}", u, e.getMessage());
            }
        }
        return Map.of("declined", true);
    }

    /**
     * The browser says "I left". If that leaves nobody in a call — no person,
     * no guest — the call ends NOW, instead of at the next two-minute sweep,
     * and an unanswered call becomes a missed call straight away (which also
     * stops the ringing on the other side). The leaver's own identity may
     * still be listed for a moment after disconnecting, so it is ignored.
     */
    @Transactional
    public Map<String, Object> left(Long meetingId) {
        Caller c = access.caller();
        CollabMeeting m = meetingService.requireVisible(c, meetingId);
        if (!CollabMeetingService.isCall(m) || m.getEndsAt() != null) return Map.of("ended", m.getEndsAt() != null);
        List<String> in = liveKit.identities(CollabMeetingService.callRef(m));
        if (in == null) return Map.of("ended", false);                  // call server not reachable: the sweep decides
        String me = "u" + c.userId() + ".";
        if (in.stream().anyMatch(id -> !id.startsWith(me) && !id.equals("u" + c.userId()))) return Map.of("ended", false);
        m.setEndsAt(LocalDateTime.now());
        m.setStatus(CollabMeeting.HELD);
        m.setUpdatedBy(c.userId());
        meetingRepository.save(m);
        meetingService.callFinished(m.getId());
        return Map.of("ended", true);
    }

    private void markAttended(CollabMeeting m, Long userId) {
        // Looking in early (tomorrow's meeting, to test the camera) is not attending it.
        if (m.getStartsAt() != null
                && LocalDateTime.now().isBefore(m.getStartsAt().minusMinutes(CollabMeetingService.JOIN_EARLY_MINUTES))) return;
        CollabMeetingAttendee a = attendeeRepository.findByMeetingIdAndUserId(m.getId(), userId).orElse(null);
        if (a == null) {
            a = CollabMeetingAttendee.builder().meetingId(m.getId()).userId(userId).attended(true).build();
            a.setTenantId(m.getTenantId());
            attendeeRepository.save(a);
        } else if (!Boolean.TRUE.equals(a.getAttended())) {
            a.setAttended(true);
            attendeeRepository.save(a);
        }

        // Somebody joined, so the meeting is happening. Nothing recorded that
        // before: a meeting the whole team attended stayed SCHEDULED for ever,
        // drifting into "Past" purely by client-side clock comparison, and
        // "Mark held" was a button a human had to remember to press.
        //
        // This is also what keeps an attended occurrence out of cancelSeries,
        // which only touches rows still marked SCHEDULED — so a stand-up that
        // ran can no longer be swept into CANCELLED by ending the recurrence.
        //
        // Guarded on the start time so that joining EARLY does not declare the
        // meeting held before it begins. An ad-hoc call starts now, so it is
        // held the moment the first person is in, which is true.
        if (CollabMeeting.SCHEDULED.equals(m.getStatus())
                && m.getStartsAt() != null
                && !m.getStartsAt().isAfter(LocalDateTime.now())) {
            m.setStatus(CollabMeeting.HELD);
            meetingRepository.save(m);
        }
    }

    /** The room page: the room, what is scheduled in it, and its past sessions. */
    @Transactional(readOnly = true)
    public Map<String, Object> room(Long roomId) {
        Caller c = access.caller();
        CollabRoom r = requireRoom(c, roomId);
        // The room's meetings, read ONCE — the card, the schedule and the
        // lists below all come from this (they were read three times).
        List<CollabMeeting> all = meetingRepository.findByRoomIdAndIsDeletedFalseOrderByStartsAtDesc(r.getId());
        Map<String, Object> out = new LinkedHashMap<>(roomMap(c, r, all));
        out.put("description", r.getDescription());
        out.put("archived", r.isArchived());
        out.put("enabled", liveKit.enabled());
        out.put("canSchedule", canSchedule(c, r));
        out.put("notes", r.getNotes());
        out.put("canEditNotes", !r.isArchived());
        LocalDateTime now = LocalDateTime.now();
        List<CollabMeeting> ms = all.stream().filter(m -> meetingService.canSee(c, m)).toList();
        List<CollabMeeting> upcomingAll = ms.stream()
                .filter(m -> CollabMeeting.SCHEDULED.equals(m.getStatus())
                        && !(m.getEndsAt() != null ? m.getEndsAt() : m.getStartsAt().plusHours(2)).isBefore(now))
                .sorted(Comparator.comparing(CollabMeeting::getStartsAt)).toList();
        // A repeating meeting is ONE row: its next occurrence, with how many are left.
        Map<String, Long> left = upcomingAll.stream().filter(m -> m.getSeriesRef() != null)
                .collect(Collectors.groupingBy(CollabMeeting::getSeriesRef, Collectors.counting()));
        Set<String> seen = new java.util.HashSet<>();
        List<CollabMeeting> upcoming = upcomingAll.stream()
                .filter(m -> m.getSeriesRef() == null || seen.add(m.getSeriesRef()))
                .limit(30).toList();
        // Sessions are what HAPPENED: held (someone joined), or written up. A
        // stand-up date nobody came to, or a cancelled one, is not a session —
        // listing them buried the real history under "Scheduled" rows.
        List<CollabMeeting> past = ms.stream().filter(m -> !upcomingAll.contains(m))
                .filter(m -> CollabMeeting.HELD.equals(m.getStatus())
                        || (m.getMinutes() != null && !m.getMinutes().isBlank()))
                .limit(30).toList();
        List<Map<String, Object>> up = meetingService.summaries(c, upcoming);
        up.forEach(x -> { if (x.get("seriesRef") != null) x.put("seriesLeft", left.get((String) x.get("seriesRef"))); });
        out.put("upcoming", up);
        List<Map<String, Object>> sessions = meetingService.summaries(c, past);
        Map<Long, Long> actions = meetingService.followUpCounts(c.tenantId(), past.stream().map(CollabMeeting::getId).toList());
        sessions.forEach(x -> x.put("actionCount", actions.getOrDefault((Long) x.get("id"), 0L)));
        out.put("past", sessions);
        // When the session now on began — "Live now · 14 min" on the stage.
        out.put("liveSince", ms.stream()
                .filter(m -> !CollabMeeting.CANCELLED.equals(m.getStatus()) && !m.getStartsAt().isAfter(now)
                        && m.getStartsAt().isAfter(now.minusHours(12))
                        && (m.getEndsAt() == null || !m.getEndsAt().isBefore(now)))
                .map(CollabMeeting::getStartsAt).min(Comparator.naturalOrder()).orElse(null));
        return out;
    }

    /**
     * Schedule a meeting in the room — once, or repeating (DAILY, WEEKDAYS,
     * WEEKLY until a date; at most 120 occurrences). Every occurrence is its
     * own meeting (agenda, minutes, attendance, follow-ups) on the room's call,
     * with the room's members invited. They are told once, not per occurrence.
     */
    @Transactional
    public Map<String, Object> scheduleInRoom(Long roomId, Map<String, Object> body) {
        requireEnabled();
        Caller c = access.caller();
        CollabRoom r = requireRoom(c, roomId);
        if (r.isArchived()) throw bad("COLLAB_ROOM_ARCHIVED", "This room is archived");
        if (!canSchedule(c, r)) {
            throw new BusinessException("COLLAB_ROOM_DENIED", "You cannot schedule meetings in this room", HttpStatus.FORBIDDEN);
        }
        LocalDateTime start = CollabMeetingService.dateTime(body.get("startsAt"), true);
        LocalDateTime end = CollabMeetingService.dateTime(body.get("endsAt"), false);
        if (end != null && end.isBefore(start)) throw bad("COLLAB_BAD_TIMES", "The meeting ends before it starts");
        java.time.Duration length = end == null ? null : java.time.Duration.between(start, end);
        String repeat = CollabMeetingService.repeatRule(body.get("repeat"));
        String zoneId = CollabMeetingService.zoneId(body.get("timeZone"));
        List<LocalDateTime> starts = "NONE".equals(repeat) ? List.of(start)
                : CollabMeetingService.occurrences(start, repeat, body.get("repeatUntil"), meetingService.zoneForOrUser(zoneId, c.userId()));
        String series = "NONE".equals(repeat) ? null : java.util.UUID.randomUUID().toString();
        String rule = series == null ? null : repeat + "|" + CollabMeetingService.untilDate(body.get("repeatUntil"));
        // A room has ONE standing schedule. A new repeating schedule REPLACES the
        // one before it — its occurrences still to come go; the ones that
        // happened, with their notes, stay. Without this, adjusting the
        // stand-up three times left three stand-ups on every day.
        int replaced = series == null ? 0 : clearSchedule(c, r);
        List<Long> members = roomMemberRepository.findByRoomId(r.getId()).stream().map(CollabRoomMember::getUserId).toList();
        String title = body.get("title") == null || body.get("title").toString().isBlank() ? r.getName() : body.get("title").toString().trim();
        Map<String, Object> mb = new LinkedHashMap<>();
        mb.put("workspaceId", r.getWorkspaceId());
        mb.put("title", title);
        mb.put("kind", body.getOrDefault("kind", "STATUS"));
        mb.put("provider", CollabMeetingService.EMBEDDED);
        mb.put("startsAt", start.toString());
        if (length != null) mb.put("endsAt", start.plus(length).toString());
        mb.put("timeZone", zoneId);
        mb.put("agenda", body.get("agenda"));
        mb.put("attendeeUserIds", members);
        // One meeting: as before. A schedule: every occurrence in two batched
        // statements (createSeries) — a weekday stand-up to March took 51 s.
        CollabMeeting firstMeeting = series == null
                ? meetingService.createCore(c, mb, r.getId(), r.getRoomRef(), null, "", null)
                : meetingService.createSeries(c, mb, starts, length, r.getId(), r.getRoomRef(), series, rule).get(0);
        // Members are told once, not per occurrence.
        String who = name(userRepository.findById(c.userId()).orElse(null));
        String msg = series == null
                ? who + " scheduled \"" + title + "\" in the room \"" + r.getName() + "\": " + meetingService.when(firstMeeting)
                : who + (replaced > 0 ? " changed the schedule of the room \"" : " set a schedule for the room \"") + r.getName() + "\": \""
                  + title + "\", " + CollabMeetingService.ruleLabel(rule) + ", from " + meetingService.when(firstMeeting);
        meetingService.notifyAttendees(firstMeeting, members, c.userId(), msg, "COLLAB_MEETING");
        if (!"false".equalsIgnoreCase(String.valueOf(body.get("emailInvite")))) {
            meetingService.emailInvites(firstMeeting, rule, false, null, false);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", starts.size());
        out.put("replaced", replaced);
        out.put("firstMeetingId", firstMeeting.getId());
        return out;
    }

    /** Remove the room's standing schedule: its occurrences still to come. */
    @Transactional
    public Map<String, Object> removeSchedule(Long roomId) {
        Caller c = access.caller();
        CollabRoom r = requireRoom(c, roomId);
        if (!canSchedule(c, r)) {
            throw new BusinessException("COLLAB_ROOM_DENIED", "You cannot change this room's schedule", HttpStatus.FORBIDDEN);
        }
        int n = clearSchedule(c, r);
        if (n > 0) {
            String who = name(userRepository.findById(c.userId()).orElse(null));
            for (CollabRoomMember mm : roomMemberRepository.findByRoomId(r.getId())) {
                if (mm.getUserId().equals(c.userId())) continue;
                try {
                    notificationService.send(mm.getUserId(), "COLLAB_ROOM", who + " removed the schedule of the room \"" + r.getName() + "\"",
                            "COLLAB_ROOM", r.getId());
                } catch (RuntimeException e) {
                    log.warn("[COLLAB] Room notification failed (non-fatal) | {}", e.getMessage());
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(room(roomId));
        out.put("removed", n);
        return out;
    }

    /** The room's running notes. Any member (or manager) of the room. */
    @Transactional
    public Map<String, Object> saveNotes(Long roomId, Map<String, Object> body) {
        Caller c = access.caller();
        CollabRoom r = requireRoom(c, roomId);
        if (r.isArchived()) throw bad("COLLAB_ROOM_ARCHIVED", "This room is archived");
        String notes = body == null || body.get("notes") == null ? null : body.get("notes").toString();
        if (notes != null && notes.length() > 20000) throw bad("COLLAB_TOO_LONG", "Room notes are limited to 20,000 characters");
        r.setNotes(notes == null || notes.isBlank() ? null : notes);
        r.setUpdatedBy(c.userId());
        roomRepository.save(r);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("notes", r.getNotes());
        out.put("updatedAt", r.getUpdatedAt());
        return out;
    }

    /** Future occurrences of the room's repeating meetings, removed. Returns how many. */
    private int clearSchedule(Caller c, CollabRoom r) {
        LocalDateTime now = LocalDateTime.now();
        int n = 0;
        for (CollabMeeting m : meetingRepository.findByRoomIdAndIsDeletedFalseOrderByStartsAtDesc(r.getId())) {
            if (m.getSeriesRef() == null || !CollabMeeting.SCHEDULED.equals(m.getStatus()) || !m.getStartsAt().isAfter(now)) continue;
            m.setDeleted(true);
            m.setUpdatedBy(c.userId());
            meetingRepository.save(m);
            n++;
        }
        return n;
    }

    /**
     * The room's standing schedule as the room shows it — null when it has
     * none. "overlapping" > 1 means older duplicate schedules are still there;
     * saving the schedule once replaces them all.
     */
    Map<String, Object> schedule(CollabRoom r, List<CollabMeeting> roomMeetings) {
        LocalDateTime now = LocalDateTime.now();
        List<CollabMeeting> future = roomMeetings.stream()
                .filter(m -> m.getSeriesRef() != null && CollabMeeting.SCHEDULED.equals(m.getStatus()))
                .filter(m -> !(m.getEndsAt() != null ? m.getEndsAt() : m.getStartsAt().plusHours(1)).isBefore(now))
                .sorted(Comparator.comparing(CollabMeeting::getStartsAt)).toList();
        if (future.isEmpty()) return null;
        CollabMeeting next = future.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("seriesRef", next.getSeriesRef());
        out.put("rule", next.getSeriesRule());
        out.put("title", next.getTitle());
        out.put("nextId", next.getId());
        out.put("nextStartsAt", next.getStartsAt());
        out.put("nextEndsAt", next.getEndsAt());
        out.put("timeZone", meetingService.zoneOf(next).getId());
        out.put("remaining", future.stream().filter(m -> next.getSeriesRef().equals(m.getSeriesRef())).count());
        out.put("overlapping", future.stream().map(CollabMeeting::getSeriesRef).distinct().count());
        return out;
    }

    /** The room's next scheduled meeting (repeating or one-off); null when nothing is coming. */
    private Map<String, Object> next(List<CollabMeeting> roomMeetings) {
        LocalDateTime now = LocalDateTime.now();
        return roomMeetings.stream()
                .filter(m -> CollabMeeting.SCHEDULED.equals(m.getStatus()))
                .filter(m -> !(m.getEndsAt() != null ? m.getEndsAt() : m.getStartsAt().plusHours(1)).isBefore(now))
                .min(Comparator.comparing(CollabMeeting::getStartsAt))
                .map(m -> {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("id", m.getId());
                    x.put("title", m.getTitle());
                    x.put("startsAt", m.getStartsAt());
                    x.put("endsAt", m.getEndsAt());
                    return x;
                }).orElse(null);
    }

    private boolean canSchedule(Caller c, CollabRoom r) {
        if (canManage(c, r)) return true;
        return c.holds(CollabMeetingService.PERM_MEETING)
                && roomMemberRepository.findByRoomIdAndUserId(r.getId(), c.userId()).isPresent();
    }

    // ══════════════════════ HELPERS ══════════════════════════════════════════

    private Map<String, Object> grant(Caller c, String room, String title) {
        User me = userRepository.findById(c.userId()).orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", liveKit.url());
        out.put("token", liveKit.joinToken(c.userId(), name(me), room, true));
        out.put("room", room);
        out.put("title", title);
        out.put("expiresIn", liveKit.ttlSeconds());
        return out;
    }

    boolean canSee(Caller c, CollabRoom r) {
        if (!r.getTenantId().equals(c.tenantId())) return false;
        if (r.getWorkspaceId() == null) return !c.guest();
        return workspaceRepository.findByIdAndTenantIdAndIsDeletedFalse(r.getWorkspaceId(), c.tenantId())
                .filter(ws -> access.canSee(c, ws)).isPresent();
    }

    boolean canManage(Caller c, CollabRoom r) {
        if (!canSee(c, r)) return false;
        if (c.userId().equals(r.getCreatedBy())) return true;
        return r.getWorkspaceId() != null && workspaceRepository.findByIdAndTenantIdAndIsDeletedFalse(r.getWorkspaceId(), c.tenantId())
                .filter(ws -> access.canManage(c, ws)).isPresent();
    }

    private CollabRoom requireRoom(Caller c, Long roomId) {
        CollabRoom r = roomRepository.findByIdAndTenantIdAndIsDeletedFalse(roomId, c.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("CollabRoom", roomId));
        if (!canSee(c, r) || (roomMemberRepository.findByRoomIdAndUserId(r.getId(), c.userId()).isEmpty() && !canManage(c, r))) {
            throw new ResourceNotFoundException("CollabRoom", roomId);
        }
        return r;
    }

    private void setMembers(Caller c, CollabRoom r, Set<Long> userIds) {
        Set<Long> allowed = meetingService.eligibleAttendees(r.getWorkspaceId(), null).stream()
                .map(p -> (Long) p.get("userId")).collect(Collectors.toSet());
        allowed.add(r.getCreatedBy());
        for (Long id : userIds) {
            if (!allowed.contains(id)) {
                throw bad("COLLAB_ROOM_MEMBER_NOT_ALLOWED", r.getWorkspaceId() != null
                        ? "Room members must be members of the workspace" : "Internal rooms are for the organisation's own staff");
            }
        }
        List<CollabRoomMember> existing = roomMemberRepository.findByRoomId(r.getId());
        for (CollabRoomMember m : existing) if (!userIds.contains(m.getUserId())) roomMemberRepository.delete(m);
        Set<Long> have = existing.stream().map(CollabRoomMember::getUserId).collect(Collectors.toSet());
        for (Long id : userIds) {
            if (have.contains(id)) continue;
            CollabRoomMember m = CollabRoomMember.builder().roomId(r.getId()).userId(id).build();
            m.setTenantId(r.getTenantId());
            roomMemberRepository.save(m);
            if (!id.equals(c.userId())) {
                try {
                    notificationService.send(id, "COLLAB_ROOM", "You were added to the call room \"" + r.getName() + "\"",
                            "COLLAB_ROOM", r.getId());
                } catch (RuntimeException e) {
                    log.warn("[COLLAB] Room notification failed (non-fatal) | {}", e.getMessage());
                }
            }
        }
    }

    /** The room as the list shows it (archived or no longer a member: just its id and name). */
    /**
     * One room's card. It used to build the caller's WHOLE room list — every
     * room, its members, its meetings, a call-server lookup each — and pick
     * this one out: 22 queries, about 2 seconds, on every 20-second refresh
     * of the room page. Now it builds only this room.
     */
    private Map<String, Object> roomMap(Caller c, CollabRoom r) {
        return roomMap(c, r, null);
    }

    private Map<String, Object> roomMap(Caller c, CollabRoom r, List<CollabMeeting> inRoom) {
        Map<String, Object> x = new LinkedHashMap<>(roomMaps(c, List.of(r), inRoom).get(0));
        x.put("archived", r.isArchived());
        return x;
    }


    private void requireEnabled() {
        if (!liveKit.enabled()) {
            throw new BusinessException("COLLAB_CALLS_OFF", "In-app calls are not set up on this server", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    static String name(User u) {
        if (u == null) return "Unknown user";
        String n = ((u.getFirstName() == null ? "" : u.getFirstName()) + " "
                + (u.getLastName() == null ? "" : u.getLastName())).trim();
        return n.isEmpty() ? u.getEmail() : n;
    }

    private static List<Long> ids(Object raw) {
        List<Long> out = new ArrayList<>();
        if (raw instanceof java.util.Collection<?> list) for (Object o : list) { Long v = longOrNull(o); if (v != null) out.add(v); }
        return out;
    }

    private static Long longOrNull(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        try { return Long.parseLong(o.toString().trim()); }
        catch (NumberFormatException e) { throw bad("COLLAB_BAD_ID", "Not an id: " + o); }
    }

    private static String required(Object o, String msg) {
        String s = o == null ? null : o.toString().trim();
        if (s == null || s.isEmpty()) throw bad("COLLAB_REQUIRED", msg);
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    private static String trim(Object o, int max) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s.length() > max ? s.substring(0, max) : s;
    }

    private static BusinessException bad(String code, String msg) { return new BusinessException(code, msg); }
}