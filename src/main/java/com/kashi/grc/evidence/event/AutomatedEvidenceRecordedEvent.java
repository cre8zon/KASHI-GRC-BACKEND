package com.kashi.grc.evidence.event;

/**
 * Published by the reuse engine when an integration run's AUTOMATED evidence
 * record is propagated. Library documents fed by that check (hybrid
 * collection) turn it into a draft version for their owner to sign off.
 */
public record AutomatedEvidenceRecordedEvent(Long evidenceRecordId, Long tenantId) {}
