package com.kashi.grc.vendor.library.repository;

import com.kashi.grc.vendor.domain.Vendor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Tuple;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;

import java.util.*;

public class VendorLibraryEntryRepositoryImpl implements VendorLibraryEntryRepositoryCustom {

    @PersistenceContext
    private EntityManager em;

    @Override
    public Set<Long> entryIdsUsedByTenant(Long tenantId) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<Long> q = cb.createQuery(Long.class);
        Root<Vendor> v = q.from(Vendor.class);
        q.select(v.<Long>get("libraryEntryId")).distinct(true).where(
                cb.equal(v.get("tenantId"), tenantId),
                cb.isFalse(v.get("isDeleted")),
                cb.isNotNull(v.get("libraryEntryId")));
        return new HashSet<>(em.createQuery(q).getResultList());
    }

    @Override
    public Map<Long, Long> tenantCounts(Collection<Long> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) return Map.of();
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<Tuple> q = cb.createTupleQuery();
        Root<Vendor> v = q.from(Vendor.class);
        q.multiselect(v.get("libraryEntryId").alias("entryId"),
                        cb.countDistinct(v.get("tenantId")).alias("tenants"))
                .where(v.get("libraryEntryId").in(entryIds), cb.isFalse(v.get("isDeleted")))
                .groupBy(v.get("libraryEntryId"));
        Map<Long, Long> out = new HashMap<>();
        for (Tuple t : em.createQuery(q).getResultList()) {
            out.put(t.get("entryId", Long.class), t.get("tenants", Long.class));
        }
        return out;
    }
}
