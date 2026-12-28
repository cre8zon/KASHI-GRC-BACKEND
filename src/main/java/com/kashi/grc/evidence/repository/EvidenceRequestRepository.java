package com.kashi.grc.evidence.repository;

import com.kashi.grc.evidence.domain.EvidenceRequest;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface EvidenceRequestRepository extends JpaRepository<EvidenceRequest, Long> {

    Optional<EvidenceRequest> findByIdAndIsDeletedFalse(Long id);

    List<EvidenceRequest> findByTenantIdAndIsDeletedFalse(Long tenantId);

    List<EvidenceRequest> findByTenantIdIsNullAndIsDeletedFalse();

    List<EvidenceRequest> findByIsDeletedFalseAndTenantIdIsNotNull();

    List<EvidenceRequest> findByTenantIdAndControlCodeInAndIsDeletedFalse(Long tenantId, Collection<String> codes);

    boolean existsByTenantIdAndSourceTemplateIdAndIsDeletedFalse(Long tenantId, Long sourceTemplateId);

    long countByTenantId(Long tenantId);

    long countByTenantIdIsNull();

    List<EvidenceRequest> findByTenantIdAndIntegrationCheckKeyAndIsDeletedFalse(Long tenantId, String integrationCheckKey);

    List<EvidenceRequest> findByTenantIdAndSourceTemplateIdInAndIsDeletedFalse(Long tenantId, Collection<Long> templateIds);
}
