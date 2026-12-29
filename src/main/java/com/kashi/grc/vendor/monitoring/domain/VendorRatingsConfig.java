package com.kashi.grc.vendor.monitoring.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;

/**
 * An organisation's own security-ratings subscription, used by vendor
 * monitoring to read each vendor's rating. One per organisation.
 *
 * The API key is the organisation's, encrypted at rest with the same
 * converter as the integration credentials, and never sent back to a browser
 * (the API returns only its last four characters).
 */
@Entity
@Table(name = "vendor_ratings_configs",
        uniqueConstraints = @UniqueConstraint(name = "uk_vendor_ratings_tenant", columnNames = "tenant_id"))
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class VendorRatingsConfig extends TenantAwareEntity {

    /** SECURITYSCORECARD | UPGUARD */
    @Column(name = "provider", nullable = false, length = 30)
    private String provider;

    @Convert(converter = com.kashi.grc.common.security.EncryptedStringConverter.class)
    @Column(name = "api_key", nullable = false, columnDefinition = "TEXT")
    private String apiKey;

    @Column(name = "is_enabled", nullable = false)
    @Builder.Default
    private boolean enabled = true;

    /** Alert when a vendor's score is below this (provider scale: 0–100 SSC, 0–950 UpGuard). Null: grade drops only. */
    @Column(name = "alert_below_score")
    private Integer alertBelowScore;

    @Column(name = "updated_by_user_id")
    private Long updatedByUserId;
}
