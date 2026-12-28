package com.kashi.grc.audit.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * The population a test samples from (all leavers in the period, every change
 * ticket…), and the sample drawn from it. The selection is made with a stored
 * random seed, so anyone can repeat it and get the same items.
 */
@Entity
@Table(name = "audit_test_populations",
        uniqueConstraints = @UniqueConstraint(name = "uq_test_population", columnNames = "test_instance_id"))
@Getter @Setter
@SuperBuilder
@NoArgsConstructor @AllArgsConstructor
public class AuditTestPopulation extends TenantAwareEntity {

    @Column(name = "engagement_id", nullable = false)    private Long engagementId;
    @Column(name = "test_instance_id", nullable = false) private Long testInstanceId;

    /** JSON array of item labels, in the order supplied. */
    @Column(name = "items_json", columnDefinition = "LONGTEXT", nullable = false) private String itemsJson;
    @Column(name = "item_count", nullable = false) private Integer itemCount;
    @Column(name = "source_note", length = 500)    private String sourceNote;

    @Column(name = "sample_size") private Integer sampleSize;
    @Column(name = "seed")        private Long seed;
    @Column(name = "selected_at") private LocalDateTime selectedAt;
    @Column(name = "selected_by") private Long selectedBy;

    @Column(name = "created_by") private Long createdBy;
}
