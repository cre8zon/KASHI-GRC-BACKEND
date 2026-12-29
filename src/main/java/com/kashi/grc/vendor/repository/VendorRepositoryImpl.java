package com.kashi.grc.vendor.repository;

import com.kashi.grc.assessment.domain.VendorAssessment;
import com.kashi.grc.assessment.domain.VendorAssessmentCycle;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.workflow.domain.WorkflowInstance;
import com.kashi.grc.workflow.enums.WorkflowStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Tuple;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;

import java.time.LocalDateTime;
import java.util.*;

public class VendorRepositoryImpl implements VendorRepositoryCustom {

    @PersistenceContext
    private EntityManager em;

    @Override
    public List<Vendor> findAllForTenant(Long tenantId) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<Vendor> q = cb.createQuery(Vendor.class);
        Root<Vendor> v = q.from(Vendor.class);
        q.select(v).where(
                cb.equal(v.get("tenantId"), tenantId),
                cb.isFalse(v.get("isDeleted")));
        return em.createQuery(q).getResultList();
    }

    @Override
    public List<Vendor> findActiveForTenant(Long tenantId) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<Vendor> q = cb.createQuery(Vendor.class);
        Root<Vendor> v = q.from(Vendor.class);
        q.select(v).where(
                cb.equal(v.get("tenantId"), tenantId),
                cb.isFalse(v.get("isDeleted")),
                cb.equal(v.get("status"), "ACTIVE"));
        return em.createQuery(q).getResultList();
    }

    @Override
    public Map<Long, LocalDateTime> lastCompletedAssessmentByVendor(Long tenantId) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<Tuple> q = cb.createTupleQuery();
        Root<VendorAssessment> a = q.from(VendorAssessment.class);
        q.multiselect(a.get("vendorId").alias("vendorId"),
                        cb.greatest(a.<LocalDateTime>get("completedAt")).alias("completedAt"))
                .where(cb.equal(a.get("tenantId"), tenantId),
                        cb.equal(a.get("status"), "COMPLETED"),
                        cb.isNotNull(a.get("completedAt")))
                .groupBy(a.get("vendorId"));
        Map<Long, LocalDateTime> out = new HashMap<>();
        for (Tuple t : em.createQuery(q).getResultList()) {
            out.put(t.get("vendorId", Long.class), t.get("completedAt", LocalDateTime.class));
        }
        return out;
    }

    @Override
    public Set<Long> vendorIdsWithOpenWork(Long tenantId) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        Set<Long> ids = new HashSet<>();

        CriteriaQuery<Long> cq = cb.createQuery(Long.class);
        Root<VendorAssessmentCycle> c = cq.from(VendorAssessmentCycle.class);
        cq.select(c.get("vendorId")).distinct(true).where(
                cb.equal(c.get("tenantId"), tenantId),
                cb.equal(c.get("status"), "ACTIVE"));
        ids.addAll(em.createQuery(cq).getResultList());

        CriteriaQuery<Long> wq = cb.createQuery(Long.class);
        Root<WorkflowInstance> w = wq.from(WorkflowInstance.class);
        wq.select(w.get("entityId")).distinct(true).where(
                cb.equal(w.get("tenantId"), tenantId),
                cb.equal(w.get("entityType"), "VENDOR"),
                w.get("status").in(WorkflowStatus.PENDING, WorkflowStatus.IN_PROGRESS, WorkflowStatus.ON_HOLD));
        ids.addAll(em.createQuery(wq).getResultList());
        ids.remove(null);
        return ids;
    }

    @Override
    public Set<String> lowerCaseNames(Long tenantId) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<String> q = cb.createQuery(String.class);
        Root<Vendor> v = q.from(Vendor.class);
        q.select(cb.lower(v.get("name"))).where(cb.equal(v.get("tenantId"), tenantId), cb.isFalse(v.get("isDeleted")));
        return new HashSet<>(em.createQuery(q).getResultList());
    }

    @Override
    public Set<String> registrationNumbers(Long tenantId) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<String> q = cb.createQuery(String.class);
        Root<Vendor> v = q.from(Vendor.class);
        q.select(v.get("registrationNumber")).where(
                cb.equal(v.get("tenantId"), tenantId),
                cb.isNotNull(v.get("registrationNumber")));
        Set<String> out = new HashSet<>();
        for (String s : em.createQuery(q).getResultList()) if (s != null) out.add(s.trim().toLowerCase());
        return out;
    }

    @Override
    public Set<Long> vendorIdsWithUsers(Long tenantId) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<Long> q = cb.createQuery(Long.class);
        Root<User> u = q.from(User.class);
        q.select(u.get("vendorId")).distinct(true).where(
                cb.equal(u.get("tenantId"), tenantId),
                cb.isNotNull(u.get("vendorId")),
                cb.isFalse(u.get("isDeleted")));
        return new HashSet<>(em.createQuery(q).getResultList());
    }
}
