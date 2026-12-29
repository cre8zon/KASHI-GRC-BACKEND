package com.kashi.grc.audit.repository;

import com.kashi.grc.audit.domain.AuditTestEvidenceRequest;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface AuditTestEvidenceRequestRepository extends JpaRepository<AuditTestEvidenceRequest, Long> {
    List<AuditTestEvidenceRequest> findByTestId(Long testId);
    Optional<AuditTestEvidenceRequest> findByTestIdAndRequestId(Long testId, Long requestId);
}
