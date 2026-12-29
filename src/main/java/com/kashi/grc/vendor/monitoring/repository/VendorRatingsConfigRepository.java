package com.kashi.grc.vendor.monitoring.repository;

import com.kashi.grc.vendor.monitoring.domain.VendorRatingsConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface VendorRatingsConfigRepository extends JpaRepository<VendorRatingsConfig, Long> {

    Optional<VendorRatingsConfig> findByTenantId(Long tenantId);
}
