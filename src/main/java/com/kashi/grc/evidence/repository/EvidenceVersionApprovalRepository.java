package com.kashi.grc.evidence.repository;

import com.kashi.grc.evidence.domain.EvidenceVersionApproval;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EvidenceVersionApprovalRepository extends JpaRepository<EvidenceVersionApproval, Long> {
    List<EvidenceVersionApproval> findByRequestId(Long requestId);
    Optional<EvidenceVersionApproval> findByEvidenceRecordId(Long evidenceRecordId);
}
