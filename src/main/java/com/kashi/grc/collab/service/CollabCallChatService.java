package com.kashi.grc.collab.service;

import com.kashi.grc.collab.domain.CollabCallGuest;
import com.kashi.grc.collab.domain.CollabMeeting;
import com.kashi.grc.collab.domain.CollabMeetingChatMessage;
import com.kashi.grc.collab.repository.CollabCallGuestRepository;
import com.kashi.grc.collab.repository.CollabMeetingAttendeeRepository;
import com.kashi.grc.collab.repository.CollabMeetingChatMessageRepository;
import com.kashi.grc.collab.service.CollabAccessService.Caller;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.usermanagement.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The chat of a call, kept on its meeting record.
 *
 * Messages travel live over the call (LiveKit). Each signed-in person in the
 * call hands the server what they see — their OWN messages, and guests'
 * messages — in small batches. The server keeps each message once (by the
 * call's message id) and decides who said it:
 *   identity "u{userId}.…"   accepted only from that user, named from their account;
 *   identity "g{requestId}.…" accepted when it is an admitted guest of THIS call
 *                            (same identity on their request), named "X (guest)".
 * Anything else — someone else's message, an unknown identity — is ignored,
 * so nobody can put words in another person's mouth.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollabCallChatService {

    private static final int MAX_BATCH = 50;
    private static final int MAX_BODY  = 4000;

    private final CollabAccessService                 access;
    private final CollabMeetingService                meetingService;
    private final CollabMeetingAttendeeRepository     attendeeRepository;
    private final CollabMeetingChatMessageRepository  chatRepository;
    private final CollabCallGuestRepository           guestRepository;
    private final UserRepository                      userRepository;

    /** The chat so far, oldest first — for the meeting page and for anyone joining late. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(Long meetingId) {
        Caller c = access.caller();
        CollabMeeting m = meetingService.requireVisible(c, meetingId);
        Set<String> seen = new HashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (CollabMeetingChatMessage x : chatRepository.findByTenantIdAndMeetingIdOrderBySentAtAscIdAsc(m.getTenantId(), m.getId())) {
            if (!seen.add(x.getClientId())) continue;          // the same message handed in twice at the same moment
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", x.getId());
            e.put("clientId", x.getClientId());
            e.put("senderUserId", x.getSenderUserId());
            e.put("senderName", x.getSenderName());
            e.put("guest", x.getSenderGuestId() != null);
            e.put("mine", c.userId().equals(x.getSenderUserId()));
            e.put("body", x.getBody());
            e.put("sentAt", x.getSentAt());
            out.add(e);
        }
        return out;
    }

    /**
     * Keep messages seen in the call. Body: { messages: [{ id, timestamp (ms),
     * text, identity }] }. Returns how many were new.
     */
    @Transactional
    public Map<String, Object> record(Long meetingId, Map<String, Object> body) {
        Caller c = access.caller();
        CollabMeeting m = meetingService.requireVisible(c, meetingId);
        boolean inCall = attendeeRepository.findByMeetingIdAndUserId(m.getId(), c.userId()).isPresent()
                || meetingService.isRoomMember(c, m) || meetingService.canRun(c, m);
        if (!inCall) throw new BusinessException("COLLAB_NOT_INVITED", "Only people in this call can keep its chat", HttpStatus.FORBIDDEN);

        Object raw = body == null ? null : body.get("messages");
        if (!(raw instanceof List<?> items) || items.isEmpty()) return Map.of("saved", 0);

        // Parse and vet first; then one query for the ids already kept.
        String myName = CollabCallService.name(userRepository.findById(c.userId()).orElse(null));
        Map<Long, CollabCallGuest> guests = new LinkedHashMap<>();
        List<CollabMeetingChatMessage> candidates = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime earliest = m.getStartsAt().minusHours(2);
        int n = 0;
        for (Object o : items) {
            if (!(o instanceof Map<?, ?> it) || ++n > MAX_BATCH) continue;
            String clientId = str(it.get("id"), 80);
            String text = it.get("text") == null ? null : it.get("text").toString();
            String identity = str(it.get("identity"), 120);
            if (clientId == null || text == null || text.isBlank() || identity == null) continue;
            if (text.length() > MAX_BODY) text = text.substring(0, MAX_BODY);

            Long senderUserId = null, senderGuestId = null;
            String senderName;
            if (identity.startsWith("u")) {
                Long uid = idOf(identity);
                if (uid == null || !uid.equals(c.userId())) continue;            // only your own words
                senderUserId = uid;
                senderName = myName;
            } else if (identity.startsWith("g")) {
                Long gid = idOf(identity);
                if (gid == null) continue;
                CollabCallGuest g = guests.computeIfAbsent(gid, k -> guestRepository.findById(k).orElse(null));
                if (g == null || !identity.equals(g.getIdentity()) || !m.getId().equals(g.getMeetingId())
                        || !m.getTenantId().equals(g.getTenantId())) continue;
                senderGuestId = gid;
                senderName = g.getDisplayName() + " (guest)";
            } else {
                continue;
            }
            LocalDateTime at = now;
            try {
                long ms = Long.parseLong(String.valueOf(it.get("timestamp")));
                LocalDateTime t = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault());
                if (!t.isBefore(earliest) && !t.isAfter(now.plusMinutes(1))) at = t;
            } catch (RuntimeException ignored) { /* the server's own time then */ }

            CollabMeetingChatMessage x = CollabMeetingChatMessage.builder()
                    .meetingId(m.getId()).clientId(clientId)
                    .senderUserId(senderUserId).senderGuestId(senderGuestId)
                    .senderName(senderName == null || senderName.isBlank() ? "Someone" : senderName)
                    .body(text).sentAt(at).build();
            x.setTenantId(m.getTenantId());
            candidates.add(x);
        }
        if (candidates.isEmpty()) return Map.of("saved", 0);

        Set<String> known = chatRepository.findByMeetingIdAndClientIdIn(m.getId(),
                        candidates.stream().map(CollabMeetingChatMessage::getClientId).collect(Collectors.toSet()))
                .stream().map(CollabMeetingChatMessage::getClientId).collect(Collectors.toSet());
        int saved = 0;
        for (CollabMeetingChatMessage x : candidates) {
            if (!known.add(x.getClientId())) continue;
            chatRepository.save(x);
            saved++;
        }
        if (saved > 0) log.debug("[COLLAB] Call chat kept | meeting={} | saved={} | by={}", m.getId(), saved, c.userId());
        return Map.of("saved", saved);
    }

    /** "u42.k3j9x" → 42; "g17.ab12cd" → 17. */
    private static Long idOf(String identity) {
        int dot = identity.indexOf('.');
        String digits = identity.substring(1, dot > 0 ? dot : identity.length());
        try { return Long.parseLong(digits); } catch (NumberFormatException e) { return null; }
    }

    private static String str(Object o, int max) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() || s.length() > max ? null : s;
    }
}
