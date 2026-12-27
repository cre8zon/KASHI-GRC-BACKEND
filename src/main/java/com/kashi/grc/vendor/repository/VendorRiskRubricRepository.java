package com.kashi.grc.vendor.repository;

import com.kashi.grc.vendor.domain.VendorRiskRubric;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface VendorRiskRubricRepository extends JpaRepository<VendorRiskRubric, Long> {

    Optional<VendorRiskRubric> findByTenantId(Long tenantId);
}
