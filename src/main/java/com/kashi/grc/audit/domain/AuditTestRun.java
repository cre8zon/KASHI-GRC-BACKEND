package com.kashi.grc.audit.domain;

import com.kashi.grc.common.domain.TenantAwareEntity;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * One performance of a test in an engagement: a sampled item, a periodic run
 * of a rolling audit, or a single walkthrough. A test with no runs behaves as
 * before; once it has runs, its result is derived from them — any failed run
 * fails the test ("2 of 25 samples failed").
 */
@Entity
@Table(name = "audit_test_runs",
        indexes = @Index(name = "idx_test_runs_instance", columnList = "test_instance_id"))
@Getter @Setter
@SuperBuilder
@NoArgsConstructor @AllArgsConstructor
public class AuditTestRun extends TenantAwareEntity {

    @Column(name = "engagement_id", nullable = false)    private Long engagementId;
    @Column(name = "test_instance_id", nullable = false) private Long testInstanceId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private Kind kind;

    /** What was tested: the sampled item, or the period ("2027-03"). */
    @Column(nullable = false, length = 300) private String label;

    /** Position of the item in the population, for SAMPLE runs. */
    @Column(name = "population_index") private Integer populationIndex;

    /** Due date of a PERIODIC run (rolling audits). */
    @Column(name = "due_at") private LocalDateTime dueAt;

    @Enumerated(EnumType.STRING)
    @Column(length = 10)
    private Result result;

    /** {"attributeKey": true|false} — a false fails the run. */
    @Column(name = "attribute_results_json", columnDefinition = "TEXT") private String attributeResultsJson;

    @Column(columnDefinition = "TEXT") private String notes;
    @Column(name = "performed_at") private LocalDateTime performedAt;
    @Column(name = "performed_by") private Long performedBy;

    public enum Kind   { SAMPLE, PERIODIC, SINGLE }
    public enum Result { PASS, FAIL, EXCEPTION }
}
