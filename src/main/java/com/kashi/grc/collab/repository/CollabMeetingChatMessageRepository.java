package com.kashi.grc.collab.repository;

import com.kashi.grc.collab.domain.CollabMeetingChatMessage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface CollabMeetingChatMessageRepository extends JpaRepository<CollabMeetingChatMessage, Long> {

    List<CollabMeetingChatMessage> findByTenantIdAndMeetingIdOrderBySentAtAscIdAsc(Long tenantId, Long meetingId);

    List<CollabMeetingChatMessage> findByMeetingIdAndClientIdIn(Long meetingId, Collection<String> clientIds);

    long countByTenantIdAndMeetingId(Long tenantId, Long meetingId);
}
