package com.kashi.grc.vendor.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;

/**
 * An organisation's own inherent-risk rubric: the points each answer on the
 * vendor's risk profile is worth, plus its own yes/no factors. One per
 * organisation; without one the platform default applies (the weights the
 * score has always used), so nothing changes until someone edits it.
 */
@Entity
@Table(name = "vendor_risk_rubrics",
        uniqueConstraints = @UniqueConstraint(name = "uk_vendor_risk_rubric_tenant", columnNames = "tenant_id"))
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class VendorRiskRubric extends TenantAwareEntity {

    /** See VendorRiskRubricStore.Rubric for the shape. */
    @Column(name = "rubric_json", nullable = false, columnDefinition = "TEXT")
    private String rubricJson;

    @Column(name = "updated_by_user_id")
    private Long updatedByUserId;
}
