package com.kashi.grc.ai.repository;

import com.kashi.grc.ai.domain.AiEnums.ChunkSourceType;

import java.util.List;

/** Criteria API lookups — see the Impl. */
public interface AiDocumentChunkRepositoryCustom {

    /**
     * Primary keys of a source's chunks. A plain read: it takes no locks, so
     * ingestion can then delete by primary key instead of by (type, id) — see
     * IngestionService step 5 for the deadlock that avoids.
     */
    List<Long> findIdsBySource(ChunkSourceType type, Long sourceId);
}