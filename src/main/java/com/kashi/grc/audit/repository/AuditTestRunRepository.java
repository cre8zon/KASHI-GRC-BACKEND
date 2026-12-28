package com.kashi.grc.audit.repository;

import com.kashi.grc.audit.domain.AuditTestRun;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AuditTestRunRepository extends JpaRepository<AuditTestRun, Long> {
    List<AuditTestRun> findByTestInstanceIdOrderByIdAsc(Long testInstanceId);
    List<AuditTestRun> findByEngagementIdAndKind(Long engagementId, AuditTestRun.Kind kind);
    List<AuditTestRun> findByKindAndResultIsNullAndDueAtBefore(AuditTestRun.Kind kind, java.time.LocalDateTime before);
    boolean existsByTestInstanceIdAndKindAndLabel(Long testInstanceId, AuditTestRun.Kind kind, String label);
}
