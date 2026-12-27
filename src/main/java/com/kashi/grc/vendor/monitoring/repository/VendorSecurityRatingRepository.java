package com.kashi.grc.vendor.monitoring.repository;

import com.kashi.grc.vendor.monitoring.domain.VendorSecurityRating;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface VendorSecurityRatingRepository extends JpaRepository<VendorSecurityRating, Long> {

    Optional<VendorSecurityRating> findFirstByTenantIdAndVendorIdOrderByCheckedAtDesc(Long tenantId, Long vendorId);
}
