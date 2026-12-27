package com.kashi.grc.vendor.monitoring.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Something that happened at a vendor after its review: a published breach,
 * a known-exploited vulnerability in its product, its website certificate
 * about to lapse, an expired security.txt.
 *
 * One row per (organisation, vendor, dedupKey) — a breach seen again
 * tomorrow is the same signal, not a new one.
 */
@Entity
@Table(name = "vendor_monitoring_signals",
        uniqueConstraints = @UniqueConstraint(name = "uk_vendor_signal",
                columnNames = {"tenant_id", "vendor_id", "dedup_key"}),
        indexes = @Index(name = "idx_vendor_signal_status", columnList = "tenant_id, status"))
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class VendorMonitoringSignal extends TenantAwareEntity {

    @Column(name = "vendor_id", nullable = false)
    private Long vendorId;

    /** BREACH | EXPLOITED_VULNERABILITY | TLS_CERTIFICATE | SECURITY_TXT */
    @Column(name = "signal_type", nullable = false, length = 40)
    private String signalType;

    /** LOW | MEDIUM | HIGH | CRITICAL */
    @Column(name = "severity", nullable = false, length = 10)
    private String severity;

    @Column(name = "title", nullable = false, length = 300)
    private String title;

    @Column(name = "detail", columnDefinition = "TEXT")
    private String detail;

    /** Where it came from — Have I Been Pwned, CISA KEV, the vendor's site. */
    @Column(name = "source", nullable = false, length = 40)
    private String source;

    @Column(name = "source_url", length = 500)
    private String sourceUrl;

    @Column(name = "occurred_on")
    private LocalDate occurredOn;

    @Column(name = "dedup_key", nullable = false, length = 200)
    private String dedupKey;

    /** NEW | ACKNOWLEDGED | DISMISSED */
    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private String status = "NEW";

    @Column(name = "first_seen_at", nullable = false)
    private LocalDateTime firstSeenAt;

    @Column(name = "last_seen_at", nullable = false)
    private LocalDateTime lastSeenAt;

    @Column(name = "decided_by")
    private Long decidedBy;

    @Column(name = "decided_at")
    private LocalDateTime decidedAt;

    @Column(name = "note", length = 1000)
    private String note;
}
