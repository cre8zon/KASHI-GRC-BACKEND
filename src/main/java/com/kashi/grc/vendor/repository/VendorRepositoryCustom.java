package com.kashi.grc.vendor.repository;

import com.kashi.grc.vendor.domain.Vendor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Criteria API lookups for vendor life-cycle work — see the Impl. */
public interface VendorRepositoryCustom {

    /** Every vendor of the organisation that is not deleted, whatever its status. */
    List<Vendor> findAllForTenant(Long tenantId);

    /** Active (not suspended, terminated or deleted) vendors of one organisation. */
    List<Vendor> findActiveForTenant(Long tenantId);

    /** vendorId → when its most recent COMPLETED assessment finished. */
    Map<Long, LocalDateTime> lastCompletedAssessmentByVendor(Long tenantId);

    /**
     * Vendors with assessment work under way: an ACTIVE cycle, or a VENDOR
     * workflow that is pending, running or on hold (onboarding starts the
     * workflow before the cycle exists).
     */
    Set<Long> vendorIdsWithOpenWork(Long tenantId);

    /** Existing vendor names of the organisation, lower-cased — duplicate check for imports. */
    Set<String> lowerCaseNames(Long tenantId);

    /** Registration numbers already used in the organisation (unique per tenant). */
    Set<String> registrationNumbers(Long tenantId);

    /** Vendors of the organisation that have at least one vendor-side user (a contact). */
    Set<Long> vendorIdsWithUsers(Long tenantId);
}
