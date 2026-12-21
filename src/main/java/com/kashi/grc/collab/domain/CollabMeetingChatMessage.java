package com.kashi.grc.collab.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * One message from a call's chat, kept on the meeting record — so what was
 * typed in the call ("here's the evidence link", "can you send the policy?")
 * is still there afterwards, next to the minutes.
 *
 * Messages travel live over the call itself (LiveKit); the people in the call
 * also hand them to the server, which keeps each one once (client_id is the
 * call's own message id). Who said it is decided by the server: a signed-in
 * person only for their own messages, a guest from their admitted request.
 */
@Entity
@Table(name = "collab_meeting_chat_messages",
        indexes = {
                @Index(name = "idx_collab_mcm_meeting", columnList = "meeting_id, sent_at"),
                @Index(name = "idx_collab_mcm_client",  columnList = "meeting_id, client_id")
        })
@Getter @Setter
@lombok.experimental.SuperBuilder
@NoArgsConstructor
public class CollabMeetingChatMessage extends TenantAwareEntity {

    @Column(name = "meeting_id", nullable = false)
    private Long meetingId;

    /** The call's own id for the message — the same for everyone who saw it. */
    @Column(name = "client_id", nullable = false, length = 80)
    private String clientId;

    /** Set for a signed-in person; NULL for a guest. */
    @Column(name = "sender_user_id")
    private Long senderUserId;

    /** Set for a guest (their admitted request); NULL for a signed-in person. */
    @Column(name = "sender_guest_id")
    private Long senderGuestId;

    @Column(name = "sender_name", nullable = false, length = 160)
    private String senderName;

    @Column(name = "body", nullable = false, columnDefinition = "TEXT")
    private String body;

    @Column(name = "sent_at", nullable = false)
    private LocalDateTime sentAt;
}
