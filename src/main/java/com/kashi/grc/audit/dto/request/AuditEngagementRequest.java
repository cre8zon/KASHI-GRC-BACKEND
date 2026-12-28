// ── AuditEngagementRequest.java ───────────────────────────────────────────────
package com.kashi.grc.audit.dto.request;

import com.kashi.grc.audit.domain.AuditEngagement;
import com.kashi.grc.audit.domain.AuditTemplate;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
public class AuditEngagementRequest {
    private Long   projectId;  // nullable — standalone engagement without project
    private Long   projectInstanceId; // set by createProjectInstance cascade — bypasses findByOriginalProjectId lookup
    @NotBlank private String name;
    private String  description;
    @NotNull(message = "templateId is required — an engagement must be created from a framework template so sections/controls can be snapshotted")
    private Long    templateId;
    private String  frameworkRef;
    private AuditTemplate.AuditType auditType;
    private Long    leadAuditorId;
    /** Auditee-side lead — assigns evidence owners and covers for stalled colleagues. */
    private Long    leadAuditeeId;
    private Long    ownerId;
    private LocalDate plannedStart;
    private LocalDate plannedEnd;
    /** Audit period — see AuditEngagement.auditKind. All optional; validated together. */
    private AuditEngagement.AuditKind auditKind;
    private LocalDate periodStart;
    private LocalDate periodEnd;
    private Long    workflowId;   // null = auto-discover by convention
}