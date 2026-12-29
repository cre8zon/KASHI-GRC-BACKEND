package com.kashi.grc.vendor.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;
import java.math.BigDecimal;

@Entity
@Table(name = "vendors")
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class Vendor extends TenantAwareEntity {

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "legal_name")
    private String legalName;

    @Column(name = "registration_number")
    private String registrationNumber;

    @Column(name = "country")
    private String country;

    @Column(name = "industry")
    private String industry;

    @Column(name = "website")
    private String website;

    @Column(name = "primary_contact_email")
    private String primaryContactEmail;

    @Column(name = "risk_classification")
    private String riskClassification;

    @Column(name = "criticality")
    private String criticality;

    @Column(name = "data_access_level")
    private String dataAccessLevel;

    @Column(name = "services_provided", columnDefinition = "TEXT")
    private String servicesProvided;

    @Column(name = "current_risk_score", precision = 5, scale = 2)
    private BigDecimal currentRiskScore;

    @Column(name = "tier_id")
    private Long tierId;

    @Column(name = "status")
    @Builder.Default
    private String status = "ONBOARDING";

    @Column(name = "is_deleted")
    @Builder.Default
    private boolean isDeleted = false;

    // ── Ownership, category and privacy ──────────────────────────────────
    //
    // Who inside the organisation answers for this vendor. The business owner
    // wants the service; the security owner signs off its risk. Both are
    // organisation-side users of the same tenant (checked on write).

    /** What kind of supplier this is — vendor_category_options. */
    @Column(name = "category", length = 50)
    private String category;

    @Column(name = "business_owner_id")
    private Long businessOwnerId;

    @Column(name = "security_owner_id")
    private Long securityOwnerId;

    /**
     * Data processing agreement: NOT_REQUIRED, REQUIRED, SENT, SIGNED.
     * Defaults to REQUIRED when the vendor touches confidential or restricted
     * data (see VendorDpa), so "DPA needed" shows without anyone remembering.
     */
    @Column(name = "dpa_status", length = 20)
    private String dpaStatus;

    @Column(name = "dpa_signed_on")
    private java.time.LocalDate dpaSignedOn;

    /** The vendor's public trust centre — where its SOC 2, ISO and policies live. */
    @Column(name = "trust_center_url", length = 500)
    private String trustCenterUrl;

    /** The Vendor Library entry this vendor is (public facts only — see VendorLibraryEntry). */
    @Column(name = "library_entry_id")
    private Long libraryEntryId;

    /**
     * Answers to the organisation's own yes/no risk factors (its rubric's
     * "factors"), as {"factorKey": true}. Keys no longer in the rubric are
     * ignored when scoring.
     */
    @Column(name = "risk_factors_json", columnDefinition = "TEXT")
    private String riskFactorsJson;
}
