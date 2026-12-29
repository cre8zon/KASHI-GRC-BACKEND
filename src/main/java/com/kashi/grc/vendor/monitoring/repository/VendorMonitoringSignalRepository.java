package com.kashi.grc.vendor.monitoring.repository;

import com.kashi.grc.vendor.monitoring.domain.VendorMonitoringSignal;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface VendorMonitoringSignalRepository extends JpaRepository<VendorMonitoringSignal, Long> {

    List<VendorMonitoringSignal> findByTenantIdAndVendorIdOrderByLastSeenAtDesc(Long tenantId, Long vendorId);

    List<VendorMonitoringSignal> findByTenantIdAndStatus(Long tenantId, String status);

    Optional<VendorMonitoringSignal> findByTenantIdAndVendorIdAndDedupKey(Long tenantId, Long vendorId, String dedupKey);

    Optional<VendorMonitoringSignal> findByIdAndTenantId(Long id, Long tenantId);
}
