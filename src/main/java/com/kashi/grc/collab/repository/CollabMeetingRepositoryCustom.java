package com.kashi.grc.collab.repository;

import com.kashi.grc.collab.domain.CollabMeeting;

import java.time.LocalDateTime;
import java.util.List;

public interface CollabMeetingRepositoryCustom {

    /**
     * "My meetings" — what one person organises or is invited to — filtered in
     * the database rather than loaded whole and filtered in memory.
     *
     * from / to     on starts_at (from inclusive, to exclusive); either may be null
     * workspaceId   a workspace's meetings; with internalOnly, only meetings outside any workspace
     * view          null = everything; "MEETINGS" = scheduled meetings, plus calls
     *               that have minutes; "CALLS" = ad-hoc calls only
     * query         words in the title (case-insensitive)
     * newestFirst   order by starts_at descending (past lists) instead of ascending
     * limit         at most this many rows (capped at 1000)
     */
    List<CollabMeeting> findMine(Long tenantId, Long userId, LocalDateTime from, LocalDateTime to,
                                 Long workspaceId, boolean internalOnly, String view, String query,
                                 boolean newestFirst, int limit);
}
