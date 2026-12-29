package com.kashi.grc.vendor.library.repository;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

/** Criteria API lookups for the Vendor Library — see the Impl. */
public interface VendorLibraryEntryRepositoryCustom {

    /** Library entries the organisation already has a vendor for: entryId set. */
    Set<Long> entryIdsUsedByTenant(Long tenantId);

    /** How many organisations use each entry (for the platform's list). */
    Map<Long, Long> tenantCounts(Collection<Long> entryIds);
}
