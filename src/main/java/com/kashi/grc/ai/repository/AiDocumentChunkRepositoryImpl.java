package com.kashi.grc.ai.repository;

import com.kashi.grc.ai.domain.AiDocumentChunk;
import com.kashi.grc.ai.domain.AiEnums.ChunkSourceType;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;

import java.util.List;

public class AiDocumentChunkRepositoryImpl implements AiDocumentChunkRepositoryCustom {

    @PersistenceContext
    private EntityManager em;

    @Override
    public List<Long> findIdsBySource(ChunkSourceType type, Long sourceId) {
        if (type == null || sourceId == null) return List.of();
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<Long> q = cb.createQuery(Long.class);
        Root<AiDocumentChunk> c = q.from(AiDocumentChunk.class);
        q.select(c.get("id")).where(cb.equal(c.get("sourceType"), type), cb.equal(c.get("sourceId"), sourceId));
        return em.createQuery(q).getResultList();
    }
}