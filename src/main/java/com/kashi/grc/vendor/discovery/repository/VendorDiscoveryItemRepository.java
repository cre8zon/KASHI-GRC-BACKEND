package com.kashi.grc.vendor.discovery.repository;

import com.kashi.grc.vendor.discovery.domain.VendorDiscoveryItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface VendorDiscoveryItemRepository extends JpaRepository<VendorDiscoveryItem, Long> {

    List<VendorDiscoveryItem> findByTenantId(Long tenantId);

    Optional<VendorDiscoveryItem> findByTenantIdAndSourceAndExternalId(Long tenantId, String source, String externalId);

    Optional<VendorDiscoveryItem> findByIdAndTenantId(Long id, Long tenantId);
}
