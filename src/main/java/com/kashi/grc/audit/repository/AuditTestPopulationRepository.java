package com.kashi.grc.audit.repository;

import com.kashi.grc.audit.domain.AuditTestPopulation;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface AuditTestPopulationRepository extends JpaRepository<AuditTestPopulation, Long> {
    Optional<AuditTestPopulation> findByTestInstanceId(Long testInstanceId);
}
