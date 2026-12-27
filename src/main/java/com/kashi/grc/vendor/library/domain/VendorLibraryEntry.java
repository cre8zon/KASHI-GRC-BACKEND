package com.kashi.grc.vendor.library.domain;

import com.kashi.grc.common.domain.BaseEntity;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * One supplier in the platform-wide Vendor Library: public facts only — who
 * the company is, where its trust centre, privacy notice, DPA and
 * sub-processor list live, and which certifications it states publicly.
 *
 * Global (no tenant). Nothing an organisation records about a vendor — its
 * risk rating, contacts, assessments, contracts — ever lands here; an
 * organisation's vendor row points at an entry (vendors.library_entry_id)
 * and copies the public facts at onboarding.
 *
 * Lifecycle: DRAFT (seeded from a tenant's onboarding, or being prepared) →
 * PUBLISHED (visible to every organisation) → RETIRED. Only the platform
 * changes entries.
 */
@Entity
@Table(name = "vendor_library_entries",
        uniqueConstraints = @UniqueConstraint(name = "uk_vendor_library_domain", columnNames = "domain"),
        indexes = @Index(name = "idx_vendor_library_status", columnList = "status"))
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class VendorLibraryEntry extends BaseEntity {

    @Column(name = "name", nullable = false, length = 255)
    private String name;

    /** Registrable host, lower case, no "www." — the identity used for matching. */
    @Column(name = "domain", nullable = false, length = 255)
    private String domain;

    @Column(name = "legal_name", length = 255)
    private String legalName;

    @Column(name = "category", length = 50)
    private String category;

    /** Same codes as vendors.industry (vendor_industry_options). */
    @Column(name = "industry", length = 50)
    private String industry;

    @Column(name = "headquarters_country", length = 100)
    private String headquartersCountry;

    @Column(name = "description", columnDefinition = "TEXT")
    private String description;

    @Column(name = "website", length = 500)
    private String website;

    @Column(name = "trust_center_url", length = 500)
    private String trustCenterUrl;

    @Column(name = "security_page_url", length = 500)
    private String securityPageUrl;

    @Column(name = "privacy_policy_url", length = 500)
    private String privacyPolicyUrl;

    @Column(name = "dpa_url", length = 500)
    private String dpaUrl;

    @Column(name = "subprocessors_url", length = 500)
    private String subprocessorsUrl;

    /** Publicly stated certifications, comma separated: SOC2_TYPE2,ISO27001,… */
    @Column(name = "certifications", length = 500)
    private String certifications;

    /** What this kind of supplier usually sees — a starting point for the risk profile. */
    @Column(name = "typical_data_access", length = 30)
    private String typicalDataAccess;

    /** DRAFT | PUBLISHED | RETIRED */
    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private String status = "DRAFT";

    /** SEEDED | PLATFORM | ONBOARDING — where the entry came from. */
    @Column(name = "source", nullable = false, length = 20)
    @Builder.Default
    private String source = "PLATFORM";

    /** The KashiGuard organisation that IS this vendor, when it runs a trust centre here. */
    @Column(name = "network_tenant_id")
    private Long networkTenantId;

    // ── AI enrichment: a proposal the platform approves field by field ──

    /** IDLE | RUNNING | READY | FAILED */
    @Column(name = "enrichment_status", length = 20)
    private String enrichmentStatus;

    @Column(name = "enrichment_error", length = 500)
    private String enrichmentError;

    /** Proposed values and the pages they came from; null once applied or discarded. */
    @Column(name = "proposal_json", columnDefinition = "TEXT")
    private String proposalJson;

    @Column(name = "proposed_at")
    private LocalDateTime proposedAt;

    @Column(name = "published_at")
    private LocalDateTime publishedAt;

    /** When a person last checked the public facts. */
    @Column(name = "reviewed_at")
    private LocalDateTime reviewedAt;

    @Column(name = "reviewed_by")
    private Long reviewedBy;

    @Column(name = "is_deleted", nullable = false)
    @Builder.Default
    private boolean isDeleted = false;
}
