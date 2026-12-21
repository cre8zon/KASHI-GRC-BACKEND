package com.kashi.grc.siteassistant.repository;

import com.kashi.grc.ai.domain.AiDocumentChunk;
import com.kashi.grc.ai.domain.AiEnums.ChunkSourceType;
import com.kashi.grc.ai.domain.AiEnums.IngestionStatus;
import com.kashi.grc.ai.domain.AiIngestionJob;
import com.kashi.grc.siteassistant.domain.SiteChatSourcePage;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class SiteChatSourcePageRepositoryImpl implements SiteChatSourcePageRepositoryCustom {

    @PersistenceContext
    private EntityManager em;

    @Override
    public Optional<SiteChatSourcePage> findByPath(String path) {
        if (path == null) return Optional.empty();
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<SiteChatSourcePage> q = cb.createQuery(SiteChatSourcePage.class);
        Root<SiteChatSourcePage> p = q.from(SiteChatSourcePage.class);
        q.select(p).where(cb.equal(p.get("path"), path));
        return em.createQuery(q).setMaxResults(1).getResultList().stream().findFirst();
    }

    @Override
    public List<SiteChatSourcePage> findActive() {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<SiteChatSourcePage> q = cb.createQuery(SiteChatSourcePage.class);
        Root<SiteChatSourcePage> p = q.from(SiteChatSourcePage.class);
        q.select(p).where(cb.isTrue(p.get("active"))).orderBy(cb.asc(p.get("path")));
        return em.createQuery(q).getResultList();
    }

    @Override
    public long countChunks(ChunkSourceType type, boolean quarantined) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<Long> q = cb.createQuery(Long.class);
        Root<AiDocumentChunk> c = q.from(AiDocumentChunk.class);
        q.select(cb.count(c)).where(
                cb.equal(c.get("sourceType"), type),
                cb.isNull(c.get("tenantId")),
                quarantined ? cb.isTrue(c.get("quarantined"))
                            : cb.and(cb.isTrue(c.get("retrievable")), cb.isFalse(c.get("quarantined"))));
        Long n = em.createQuery(q).getSingleResult();
        return n == null ? 0 : n;
    }

    @Override
    public List<Map<String, Object>> recentFailedJobs(LocalDateTime since) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<AiIngestionJob> q = cb.createQuery(AiIngestionJob.class);
        Root<AiIngestionJob> j = q.from(AiIngestionJob.class);
        q.select(j).where(
                j.get("sourceType").in(ChunkSourceType.WEBSITE_PAGE, ChunkSourceType.WEBSITE_POST),
                cb.equal(j.get("status"), IngestionStatus.FAILED),
                cb.greaterThanOrEqualTo(j.<LocalDateTime>get("createdAt"), since))
         .orderBy(cb.desc(j.get("id")));
        return em.createQuery(q).setMaxResults(20).getResultList().stream().map(x -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", x.getId());
            m.put("type", x.getSourceType());
            m.put("sourceId", x.getSourceId());
            m.put("at", x.getCreatedAt());
            m.put("error", x.getErrorMessage());
            return m;
        }).toList();
    }
}
