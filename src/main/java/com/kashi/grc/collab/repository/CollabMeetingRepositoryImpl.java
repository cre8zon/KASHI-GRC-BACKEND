package com.kashi.grc.collab.repository;

import com.kashi.grc.collab.domain.CollabMeeting;
import com.kashi.grc.collab.domain.CollabMeetingAttendee;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

public class CollabMeetingRepositoryImpl implements CollabMeetingRepositoryCustom {

    @PersistenceContext
    private EntityManager em;

    @Override
    public List<CollabMeeting> findMine(Long tenantId, Long userId, LocalDateTime from, LocalDateTime to,
                                        Long workspaceId, boolean internalOnly, String view, String query,
                                        boolean newestFirst, int limit) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<CollabMeeting> cq = cb.createQuery(CollabMeeting.class);
        Root<CollabMeeting> m = cq.from(CollabMeeting.class);

        // Invited to it: a row in collab_meeting_attendees.
        Subquery<Long> invited = cq.subquery(Long.class);
        Root<CollabMeetingAttendee> a = invited.from(CollabMeetingAttendee.class);
        invited.select(a.get("meetingId")).where(
                cb.equal(a.get("tenantId"), tenantId),
                cb.equal(a.get("userId"), userId));

        List<Predicate> where = new ArrayList<>();
        where.add(cb.equal(m.get("tenantId"), tenantId));
        where.add(cb.isFalse(m.get("isDeleted")));
        where.add(cb.or(cb.equal(m.get("organizerId"), userId), m.get("id").in(invited)));
        if (from != null) where.add(cb.greaterThanOrEqualTo(m.get("startsAt"), from));
        if (to != null)   where.add(cb.lessThan(m.get("startsAt"), to));
        if (internalOnly) where.add(cb.isNull(m.get("workspaceId")));
        else if (workspaceId != null) where.add(cb.equal(m.get("workspaceId"), workspaceId));
        if ("CALLS".equals(view)) {
            where.add(cb.equal(m.get("kind"), "CALL"));
        } else if ("MEETINGS".equals(view)) {
            where.add(cb.or(
                    cb.notEqual(m.get("kind"), "CALL"),
                    cb.and(cb.isNotNull(m.get("minutes")), cb.notEqual(m.get("minutes"), ""))));
        }
        if (query != null && !query.isBlank()) {
            String like = "%" + query.trim().toLowerCase()
                    .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            where.add(cb.like(cb.lower(m.get("title")), like, '!'));
        }
        cq.where(where.toArray(new Predicate[0]));
        cq.orderBy(newestFirst ? cb.desc(m.get("startsAt")) : cb.asc(m.get("startsAt")),
                   newestFirst ? cb.desc(m.get("id")) : cb.asc(m.get("id")));
        return em.createQuery(cq)
                .setMaxResults(limit > 0 ? Math.min(limit, 1000) : 500)
                .getResultList();
    }
}
