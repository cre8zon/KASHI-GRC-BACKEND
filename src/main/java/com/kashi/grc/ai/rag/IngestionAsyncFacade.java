package com.kashi.grc.ai.rag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Async entry point for ingestion.
 *
 * ── WHY A SEPARATE BEAN AND NOT AN @Async METHOD ON IngestionService ─────────
 * Same proxy trap as AiInteractionRecorder, one layer worse. An @Async method
 * calling a @Transactional method on the same bean bypasses the transaction
 * proxy, so the ingestion would run off the request thread but WITHOUT the
 * transaction it declares — chunk rows written outside any transactional
 * boundary, with no rollback if the vector upsert fails partway.
 *
 * Crossing a real bean boundary makes both annotations take effect. This is the
 * kind of bug that produces a half-written corpus and no error anywhere.
 *
 * Everything here is fire-and-forget. Ingestion must never sit on the critical
 * path of a policy save: it is a network call to a third party with its own
 * latency and its own outages, and a user pressing Save should not be able to
 * see any of that.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IngestionAsyncFacade {

    private final IngestionService ingestionService;

    @Async("aiTaskExecutor")
    public void ingest(IngestionService.IngestRequest req) {
        // A lock conflict is worth another go — the other transaction has
        // finished by then. It surfaces here as the deadlock itself or, since
        // ingest() catches it and records the failure inside the doomed
        // transaction, as "Transaction silently rolled back". Anything else is
        // a real fault and is not retried.
        for (int attempt = 1; ; attempt++) {
            try {
                ingestionService.ingest(req);
                if (attempt > 1) log.info("[AI-INGEST] {}#{} indexed on attempt {}", req.sourceType(), req.sourceId(), attempt);
                return;
            } catch (Exception e) {
                if (attempt < 3 && lockConflict(e)) {
                    log.warn("[AI-INGEST] {}#{} hit a lock conflict — retrying (attempt {})",
                            req.sourceType(), req.sourceId(), attempt + 1);
                    try { Thread.sleep(400L * attempt + ThreadLocalRandom.current().nextInt(600)); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                    continue;
                }
                log.error("[AI-INGEST] async ingestion failed for {}#{}: {}",
                        req.sourceType(), req.sourceId(), e.getMessage());
                return;
            }
        }
    }

    private static boolean lockConflict(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.dao.PessimisticLockingFailureException
                    || t instanceof org.springframework.transaction.UnexpectedRollbackException) return true;
            String m = t.getMessage();
            if (m != null && (m.contains("Deadlock found") || m.contains("Lock wait timeout"))) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    @Async("aiTaskExecutor")
    public void reindexStale() {
        try {
            ingestionService.reindexStale();
        } catch (Exception e) {
            log.error("[AI-INGEST] reindex sweep failed: {}", e.getMessage());
        }
    }
}