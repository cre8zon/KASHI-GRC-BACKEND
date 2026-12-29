package com.kashi.grc.vendor.discovery.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * A third-party app found in use at the organisation — from its Google
 * Workspace or Microsoft connector, or an uploaded list — that may or may not
 * be a managed vendor yet.
 *
 * NEW        found, nobody has looked at it
 * ONBOARDED  added as a vendor (vendorId set)
 * LINKED     belongs to an existing vendor (vendorId set)
 * IGNORED    not a vendor relationship (personal tool, internal app, …)
 */
@Entity
@Table(name = "vendor_discovery_items",
        uniqueConstraints = @UniqueConstraint(name = "uk_vendor_discovery_app",
                columnNames = {"tenant_id", "source", "external_id"}),
        indexes = @Index(name = "idx_vendor_discovery_status", columnList = "tenant_id, status"))
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class VendorDiscoveryItem extends TenantAwareEntity {

    /** GOOGLE_WORKSPACE | MICROSOFT | UPLOAD */
    @Column(name = "source", nullable = false, length = 30)
    private String source;

    /** OAuth client id / Entra appId / the uploaded name. */
    @Column(name = "external_id", nullable = false, length = 255)
    private String externalId;

    @Column(name = "name", nullable = false, length = 255)
    private String name;

    @Column(name = "domain", length = 255)
    private String domain;

    @Column(name = "publisher", length = 255)
    private String publisher;

    /** People who granted it access (Google), or the uploaded count. */
    @Column(name = "user_count")
    private Integer userCount;

    /** An administrator consented for the whole organisation (Microsoft). */
    @Column(name = "all_users", nullable = false)
    @Builder.Default
    private boolean allUsers = false;

    /** OAuth scopes granted, space separated (Google tokens, Microsoft consents). */
    @Column(name = "scopes", columnDefinition = "TEXT")
    private String scopes;

    /** Looks like an AI service — the shadow-AI view. */
    @Column(name = "ai_tool", nullable = false)
    @Builder.Default
    private boolean aiTool = false;

    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private String status = "NEW";

    @Column(name = "vendor_id")
    private Long vendorId;

    @Column(name = "library_entry_id")
    private Long libraryEntryId;

    @Column(name = "first_seen_at", nullable = false)
    private LocalDateTime firstSeenAt;

    @Column(name = "last_seen_at", nullable = false)
    private LocalDateTime lastSeenAt;

    @Column(name = "decided_by")
    private Long decidedBy;

    @Column(name = "decided_at")
    private LocalDateTime decidedAt;
}
