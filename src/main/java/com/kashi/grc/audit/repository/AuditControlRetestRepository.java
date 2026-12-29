package com.kashi.grc.audit.repository;

import com.kashi.grc.audit.domain.AuditControlRetest;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface AuditControlRetestRepository extends JpaRepository<AuditControlRetest, Long> {
    List<AuditControlRetest> findByControlInstanceIdAndTenantIdOrderByRetestedAtDesc(Long controlInstanceId, Long tenantId);
    List<AuditControlRetest> findByEngagementIdAndTenantIdOrderByRetestedAtDesc(Long engagementId, Long tenantId);
    List<AuditControlRetest> findByControlInstanceIdIn(Collection<Long> controlInstanceIds);
}
