package com.kashi.grc.vendor.repository;

import com.kashi.grc.vendor.domain.VendorCertificate;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** Simple derived queries only. */
@Repository
public interface VendorCertificateRepository extends JpaRepository<VendorCertificate, Long> {

    List<VendorCertificate> findByTenantIdAndVendorIdAndIsDeletedFalseOrderByExpiresOnDesc(Long tenantId, Long vendorId);

    List<VendorCertificate> findByTenantIdAndIsDeletedFalse(Long tenantId);

    Optional<VendorCertificate> findByIdAndTenantIdAndIsDeletedFalse(Long id, Long tenantId);
}
