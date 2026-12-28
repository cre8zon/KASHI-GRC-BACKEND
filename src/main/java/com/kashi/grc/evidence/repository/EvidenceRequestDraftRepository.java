package com.kashi.grc.evidence.repository;

import com.kashi.grc.evidence.domain.EvidenceRequestDraft;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EvidenceRequestDraftRepository extends JpaRepository<EvidenceRequestDraft, Long> {
    List<EvidenceRequestDraft> findByRequestIdAndTenantIdOrderByCreatedAtDesc(Long requestId, Long tenantId);
    List<EvidenceRequestDraft> findByRequestIdAndStatus(Long requestId, EvidenceRequestDraft.Status status);
    Optional<EvidenceRequestDraft> findByIdAndTenantId(Long id, Long tenantId);
    boolean existsByRequestIdAndRunRecordId(Long requestId, Long runRecordId);
}
