package com.kashi.grc.vendor.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;

/**
 * A vendor's assurance certificate or report — SOC 2 or ISO 27001 — with the
 * dates that decide whether it still counts.
 *
 * A tier can say "requires SOC 2" / "requires ISO 27001" (VendorTier). Those
 * flags were stored and never checked. This is what they are checked against:
 * the organisation's CISO cannot approve an assessment's final risk rating
 * while a certificate the vendor's tier requires is missing or expired
 * (VendorCertificateService.requireForApproval).
 *
 * The file itself is an ordinary Document (uploaded through the document
 * pipeline, linked to the VENDOR); this row adds what a document has no field
 * for — which standard it proves and until when.
 */
@Entity
@Table(name = "vendor_certificates", indexes = {
        @Index(name = "idx_vendor_cert_vendor", columnList = "tenant_id, vendor_id")
})
@Getter @Setter @lombok.experimental.SuperBuilder @NoArgsConstructor @AllArgsConstructor
public class VendorCertificate extends TenantAwareEntity {

    /** SOC2_TYPE1 | SOC2_TYPE2 | ISO27001 */
    @Column(name = "certificate_type", nullable = false, length = 30)
    private String certificateType;

    @Column(name = "vendor_id", nullable = false)
    private Long vendorId;

    /** Audit firm or certification body, as written on the report. */
    @Column(name = "issued_by", length = 255)
    private String issuedBy;

    @Column(name = "issued_on")
    private LocalDate issuedOn;

    /** Last day it counts. Required: a certificate with no end date can't be judged current. */
    @Column(name = "expires_on", nullable = false)
    private LocalDate expiresOn;

    /** The uploaded file (documents.id). */
    @Column(name = "document_id")
    private Long documentId;

    @Column(name = "notes", columnDefinition = "TEXT")
    private String notes;

    @Column(name = "uploaded_by")
    private Long uploadedBy;

    @Column(name = "is_deleted")
    @Builder.Default
    private boolean isDeleted = false;
}
