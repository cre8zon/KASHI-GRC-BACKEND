package com.kashi.grc.siteassistant.repository;

import com.kashi.grc.ai.domain.AiEnums.ChunkSourceType;
import com.kashi.grc.siteassistant.domain.SiteChatSourcePage;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Criteria API lookups — see the Impl. */
public interface SiteChatSourcePageRepositoryCustom {

    Optional<SiteChatSourcePage> findByPath(String path);

    /** Pages currently answerable from. */
    List<SiteChatSourcePage> findActive();

    /**
     * Platform-wide chunks of a website type: retrievable ones, or (quarantined
     * = true) ones the injection scanner held back.
     */
    long countChunks(ChunkSourceType type, boolean quarantined);

    /** Website indexing jobs that failed since a moment, newest first (id, type, source, error). */
    List<Map<String, Object>> recentFailedJobs(LocalDateTime since);
}
