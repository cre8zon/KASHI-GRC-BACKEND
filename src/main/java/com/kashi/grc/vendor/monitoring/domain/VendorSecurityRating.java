package com.kashi.grc.vendor.monitoring.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** A vendor's security rating as read from the organisation's ratings provider — one row per reading. */
@Entity
@Table(name = "vendor_security_ratings",
        indexes = @Index(name = "idx_vendor_rating_vendor", columnList = "tenant_id, vendor_id, checked_at"))
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class VendorSecurityRating extends TenantAwareEntity {

    @Column(name = "vendor_id", nullable = false)
    private Long vendorId;

    @Column(name = "provider", nullable = false, length = 30)
    private String provider;

    @Column(name = "score", precision = 7, scale = 2)
    private BigDecimal score;

    /** A–F. */
    @Column(name = "grade", length = 4)
    private String grade;

    /** The highest score on this provider's scale (100 or 950), so the screen can say "82 / 100". */
    @Column(name = "scale_max")
    private Integer scaleMax;

    @Column(name = "domain", length = 255)
    private String domain;

    @Column(name = "profile_url", length = 500)
    private String profileUrl;

    @Column(name = "checked_at", nullable = false)
    private LocalDateTime checkedAt;
}
