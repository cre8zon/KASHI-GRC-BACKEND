package com.kashi.grc.vendor.service;

import com.kashi.grc.common.config.multitenancy.TenantContext;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.notification.service.NotificationService;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.usermanagement.dto.request.ResendInvitationRequest;
import com.kashi.grc.usermanagement.repository.UserRepository;
import com.kashi.grc.usermanagement.service.auth.AuthService;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.repository.VendorRepository;
import com.kashi.grc.workflow.domain.Workflow;
import com.kashi.grc.workflow.dto.request.StartWorkflowRequest;
import com.kashi.grc.workflow.repository.WorkflowRepository;
import com.kashi.grc.workflow.service.WorkflowEngineService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/**
 * Starts the assessment for vendors that are registered but have nothing
 * running: vendors brought in by bulk import, and vendors whose re-assessment
 * is due. One vendor or a selection, the same path.
 *
 * ── WHAT "START" DOES, PER VENDOR ─────────────────────────────────────────
 *   1. Refuses a vendor that already has work under way (an active cycle or a
 *      running VENDOR workflow) — two cycles at once would split the vendor's
 *      answers across two assessments.
 *   2. Needs the vendor's contact (a vendor-side user). Imported contacts are
 *      created WITHOUT an email, so nobody is invited to a platform with
 *      nothing to do. If the contact has never signed in, the invitation goes
 *      out now, together with the assessment.
 *   3. Starts the organisation's VENDOR workflow — the same one onboarding
 *      starts, chosen the same way. The cycle and the assessment follow from
 *      the workflow exactly as for a newly onboarded vendor.
 *
 * ── WHY IN THE BACKGROUND ─────────────────────────────────────────────────
 * One workflow start takes 10–30 s on a remote database (role resolution,
 * automatic steps, the template snapshot — see vendorsApi.restartWorkflow's
 * 90 s timeout). Twenty in one request would time out. The request checks
 * everything it can up front and answers at once with what was accepted and
 * what was skipped; the starts then run one by one, each in its own
 * transaction so one failure doesn't undo the others, and the person who
 * asked gets a notification for each.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VendorAssessmentStartService {

    private static final String[] MANAGE_PERMS = {"vendor.lifecycle"};
    private static final int MAX_PER_REQUEST = 50;

    private final VendorRepository          vendorRepository;
    private final UserRepository            userRepository;
    private final WorkflowRepository        workflowRepository;
    private final VendorWorkflowChooser     workflowChooser;
    private final WorkflowEngineService     workflowEngineService;
    private final AuthService               authService;
    private final NotificationService       notificationService;
    private final UtilityService            utilityService;
    private final PermissionGate            permissionGate;
    private final PlatformTransactionManager txManager;

    public Map<String, Object> start(List<Long> vendorIds) {
        permissionGate.require(MANAGE_PERMS);
        User me = utilityService.getLoggedInDataContext();
        Long tenantId = me.getTenantId();
        List<Long> ids = vendorIds == null ? List.of() : vendorIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) throw new BusinessException("NO_VENDORS", "Choose at least one vendor.");
        if (ids.size() > MAX_PER_REQUEST) {
            throw new BusinessException("TOO_MANY_VENDORS",
                    "Start at most " + MAX_PER_REQUEST + " vendors at a time.");
        }

        Set<Long> busy = vendorRepository.vendorIdsWithOpenWork(tenantId);
        boolean canInvite = permissionGate.hasAny("USER_EDIT") || permissionGate.isPlatform();

        List<Map<String, Object>> accepted = new ArrayList<>();
        List<Map<String, Object>> skipped  = new ArrayList<>();
        List<Plan> plans = new ArrayList<>();
        for (Long id : ids) {
            Vendor v = vendorRepository.findByIdAndTenantIdAndIsDeletedFalse(id, tenantId).orElse(null);
            if (v == null) { skipped.add(row(id, null, "Vendor not found.")); continue; }
            if (!"ACTIVE".equals(v.getStatus())) { skipped.add(row(id, v.getName(), "Vendor is " + lower(v.getStatus()) + ".")); continue; }
            if (busy.contains(id)) { skipped.add(row(id, v.getName(), "An assessment is already in progress.")); continue; }
            User contact = contactOf(v);
            if (contact == null) {
                skipped.add(row(id, v.getName(), "No vendor contact yet — add one on the vendor's page."));
                continue;
            }
            boolean invite = neverSignedIn(contact);
            if (invite && !canInvite) {
                skipped.add(row(id, v.getName(), contact.getEmail()
                        + " hasn't been invited yet, and inviting needs user-management rights. Ask an administrator."));
                continue;
            }
            plans.add(new Plan(v.getId(), v.getName(), contact.getId(), contact.getEmail(), invite,
                    workflowChooser.forVendor(v).orElse(null)));
            Map<String, Object> a = row(id, v.getName(), null);
            a.put("invites", invite ? contact.getEmail() : null);
            accepted.add(a);
        }
        if (!plans.isEmpty()) {
            Long workflowId = resolveWorkflowId(tenantId);     // fail now, not in the background
            runInBackground(plans, workflowId, tenantId, me.getId());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", accepted);
        out.put("skipped", skipped);
        return out;
    }

    // ── background ────────────────────────────────────────────────────────

    /** tierWorkflowId: the vendor's tier's workflow, null for the default. */
    private record Plan(Long vendorId, String vendorName, Long contactId, String contactEmail, boolean invite,
                        Long tierWorkflowId) {}

    private void runInBackground(List<Plan> plans, Long workflowId, Long tenantId, Long initiatedBy) {
        SecurityContext security = SecurityContextHolder.getContext();
        Long tenantCtx = TenantContext.getCurrentTenant();
        Thread t = new Thread(() -> {
            SecurityContextHolder.setContext(security);
            if (tenantCtx != null) TenantContext.setCurrentTenant(tenantCtx);
            TransactionTemplate tx = new TransactionTemplate(txManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            try {
                for (Plan p : plans) {
                    try {
                        tx.executeWithoutResult(s -> startOne(p, workflowId, tenantId, initiatedBy));
                        notificationService.send(initiatedBy, "VENDOR_ASSESSMENT_STARTED",
                                "Assessment started for " + p.vendorName()
                                        + (p.invite() ? " — " + p.contactEmail() + " has been invited." : "."),
                                "VENDOR", p.vendorId());
                        log.info("[VENDOR-START] started | vendorId={} | invited={}", p.vendorId(), p.invite());
                    } catch (Exception e) {
                        log.error("[VENDOR-START] failed | vendorId={} | {}", p.vendorId(), e.getMessage());
                        notificationService.send(initiatedBy, "VENDOR_ASSESSMENT_START_FAILED",
                                "Couldn't start the assessment for " + p.vendorName() + ": "
                                        + (e.getMessage() == null ? "unexpected error" : e.getMessage()),
                                "VENDOR", p.vendorId());
                    } finally {
                        UtilityService.clearRequestCache();
                    }
                }
            } finally {
                SecurityContextHolder.clearContext();
                TenantContext.clear();
                UtilityService.clearRequestCache();
            }
        }, "vendor-assessment-start");
        t.setDaemon(true);
        t.start();
    }

    private void startOne(Plan p, Long workflowId, Long tenantId, Long initiatedBy) {
        // Re-checked inside the transaction: someone may have started it by hand meanwhile.
        if (vendorRepository.vendorIdsWithOpenWork(tenantId).contains(p.vendorId())) {
            throw new BusinessException("ALREADY_STARTED", "an assessment is already in progress");
        }
        if (p.invite()) {
            ResendInvitationRequest inv = new ResendInvitationRequest();
            inv.setUserId(p.contactId());
            inv.setEmail(p.contactEmail());
            inv.setSendEmail(true);
            authService.resendInvitation(inv);
        }
        StartWorkflowRequest wf = new StartWorkflowRequest();
        wf.setWorkflowId(p.tierWorkflowId() != null ? p.tierWorkflowId() : workflowId);
        wf.setEntityId(p.vendorId());
        wf.setEntityType("VENDOR");
        wf.setPriority("MEDIUM");
        workflowEngineService.startWorkflow(wf, tenantId, initiatedBy);
    }

    // ── helpers ───────────────────────────────────────────────────────────

    /**
     * The vendor's contact — by the email the vendor records, else the
     * earliest vendor user. Same rule VendorController uses for vrmUserId.
     */
    private User contactOf(Vendor v) {
        List<User> users = userRepository.findByVendorIdAndIsDeletedFalse(v.getId());
        if (users.isEmpty()) return null;
        String email = v.getPrimaryContactEmail();
        return users.stream()
                .filter(u -> email != null && !email.isBlank() && email.equalsIgnoreCase(u.getEmail()))
                .findFirst()
                .orElseGet(() -> users.stream().min(Comparator.comparing(User::getId)).orElse(null));
    }

    private static boolean neverSignedIn(User u) {
        return u.getLastLogin() == null && !Boolean.FALSE.equals(u.getPasswordResetRequired());
    }

    /** Same order as onboarding: the organisation's own VENDOR workflow, else the global one; highest version. */
    private Long resolveWorkflowId(Long tenantId) {
        Long own = highestVersion(workflowRepository.findByTenantIdAndEntityTypeAndIsActiveTrue(tenantId, "VENDOR"));
        if (own != null) return own;
        Long global = highestVersion(workflowRepository.findByTenantIdIsNullAndEntityTypeAndIsActiveTrue("VENDOR"));
        if (global != null) return global;
        throw new BusinessException("NO_VENDOR_WORKFLOW",
                "No active vendor workflow is published, so no assessment can start.", HttpStatus.UNPROCESSABLE_ENTITY);
    }

    private static Long highestVersion(List<Workflow> candidates) {
        return candidates.stream()
                // Tie → the oldest: the main workflow, never a newer one beside it (onboarding does the same).
                .max(Comparator.comparing(Workflow::getVersion, Comparator.nullsFirst(Comparator.<Integer>naturalOrder()))
                        .thenComparing(Workflow::getId, Comparator.reverseOrder()))
                .map(Workflow::getId)
                .orElse(null);
    }

    private static Map<String, Object> row(Long id, String name, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("vendorId", id);
        m.put("name", name);
        if (reason != null) m.put("reason", reason);
        return m;
    }

    private static String lower(String s) { return s == null ? "inactive" : s.toLowerCase(); }
}
