package com.kashi.grc.usermanagement.controller;

import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.dto.PageDetails;
import com.kashi.grc.common.dto.PaginatedResponse;
import com.kashi.grc.common.util.Constants;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.usermanagement.domain.UserStatus;
import com.kashi.grc.usermanagement.dto.request.*;
import com.kashi.grc.usermanagement.dto.response.UserAccessSummary;
import com.kashi.grc.usermanagement.dto.response.UserResponse;
import com.kashi.grc.usermanagement.service.user.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * User management endpoints.
 /**
 * User management endpoints.
 * Tenant is resolved from the JWT — never passed as a request parameter.
 * POST   /v1/users                          Create user
 * POST   /v1/users/bulk-upload              Bulk CSV import
 * GET    /v1/users/{userId}                 Get user by ID
 * GET    /v1/users                          List (paginated + search + filter + sort)
 * PUT    /v1/users/{userId}                 Update user
 * DELETE /v1/users/{userId}                 Soft-delete
 * PATCH  /v1/users/{userId}/suspend         Suspend-user
 * PATCH  /v1/users/{userId}/activate        Activate-user
 * PATCH  /v1/users/{userId}/status          Change status
 * GET    /v1/users/{userId}/responsibilities Pre-deactivation check
 * POST   /v1/users/{userId}/deactivate      Deactivate-user
 * POST   /v1/users/{userId}/reactivate      Reactivate-user
 * PUT    /v1/users/password                 Change own password
 * GET    /v1/users/{userId}/access-summary  Full access profile
 * GET    /v1/users/{userId}/activity-log    Access-history
 * GET    /v1/users/lookup?ids=1,2,3         Names for many ids in one call
 * All endpoints require: Authorization: Bearer <token>
 *                        X-Tenant-ID: <tenantId>
 */
@Slf4j
@RestController
@RequestMapping("/v1/users")
@Tag(name = "User Management", description = "CRUD and lifecycle management for users")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;
    private final com.kashi.grc.usermanagement.service.user.UserLifecycleService lifecycle;
    private final com.kashi.grc.usermanagement.service.user.OrgOwnerService orgOwnerService;
    private final com.kashi.grc.usermanagement.repository.UserTenantMembershipRepository membershipRepository;
    private final UtilityService utilityService;
    private final com.kashi.grc.usermanagement.repository.UserRepository userRepository;

    // ── CREATE ────────────────────────────────────────────────────
    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping
    @Operation(summary = "Provision a new user")
    public ResponseEntity<ApiResponse<UserResponse>> createUser(
            @Valid @RequestBody UserCreateRequest request) {
        UserResponse user = userService.createUser(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(user));
    }

    // ── BULK USER UPLOAD ─────────────────────────────────────────────
    @PostMapping(value = "/bulk-upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Bulk create users from CSV")
    public ResponseEntity<ApiResponse<Map<String, Object>>> bulkUpload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(required = false) Long defaultRoleId,
            @RequestParam(defaultValue = "true") boolean sendWelcomeEmails) {
        return ResponseEntity.ok(ApiResponse.success(
                userService.bulkUpload(file, defaultRoleId, sendWelcomeEmails)));
    }

    // ── GET BY ID ─────────────────────────────────────────────────
    @GetMapping("/{userId}")
    @Operation(summary = "Get user details by ID")
    public ResponseEntity<ApiResponse<UserResponse>> getUser(
            @PathVariable Long userId) {
        UserResponse user = userService.getUserById(userId);
        return ResponseEntity.ok(ApiResponse.success(user));
    }

    // ── LOOKUP (names for many ids, one call) ─────────────────────
    /**
     * Display names for a set of user ids — what list columns and detail fields
     * need to turn a raw id into "Sneha Kapoor".
     *
     * WHY: the frontend resolved each id with its own GET /v1/users/{id}, which
     * builds the FULL user (roles, attributes — 6–10 queries) to show one name.
     * A list of 10 rows with three user columns made ~30 such calls; one page
     * was measured at 29. This returns only the name fields for up to 200 ids in
     * two queries.
     *
     * Visibility is exactly getUserById's: a user of this tenant, or anyone with
     * a usable membership here (an external auditor working in it). Ids the
     * caller may not see are simply absent from the result.
     */
    @GetMapping("/lookup")
    @Operation(summary = "Display names for many user ids in one call (?ids=1,2,3)")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> lookupUsers(
            @RequestParam(name = "ids") List<Long> ids) {
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        List<Long> wanted = ids == null ? List.of() : ids.stream()
                                                      .filter(java.util.Objects::nonNull).distinct().limit(200).toList();
        if (wanted.isEmpty()) return ResponseEntity.ok(ApiResponse.success(List.of()));

        List<Map<String, Object>> out = new ArrayList<>();
        for (var u : userRepository.findAllById(wanted)) {
            if (u.isDeleted()) continue;
            boolean visible = java.util.Objects.equals(u.getTenantId(), tenantId)
                    || membershipRepository.findByUserIdAndTenantId(u.getId(), tenantId)
                    .map(m -> m.isUsable()).orElse(false);
            if (!visible) continue;
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id",        u.getId());
            m.put("firstName", u.getFirstName());
            m.put("lastName",  u.getLastName());
            m.put("fullName",  u.getFullName());
            m.put("email",     u.getEmail());
            out.add(m);
        }
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    // ── LIST (paginated + filtered) ───────────────────────────────
    /**
     * List users with pagination, search, filter, and sort.
     * Query params:
     *   skip=0  take=20
     *   search=firstname=john;email=@acme
     *   filterBy=status=ACTIVE;department=IT
     *   sortBy=email  sortDirection=asc
     */
    @GetMapping
    @Operation(summary = "List users — paginated, filterable, searchable, sortable")
    public ResponseEntity<ApiResponse<PaginatedResponse<UserResponse>>> listUsers(
            @RequestParam Map<String, String> allParams) {
        String side    = allParams.get("side");  // ← extract before passing to pageDetails
        boolean noRoles = "true".equalsIgnoreCase(allParams.get("noRoles"));
        // Optional role filter — e.g. leadAuditorId picker requests role LEAD_AUDITOR.
        Long roleId = null;
        String roleIdStr = allParams.get("roleId");
        if (roleIdStr != null && !roleIdStr.isBlank()) {
            try { roleId = Long.parseLong(roleIdStr); } catch (NumberFormatException ignored) {}
        }
        // vendorId filter: org-admin drilling into a specific vendor's team,
        // OR scoping override. Vendor-side users are always scoped to their own
        // vendor by the service (via loggedInUser.getVendorId()) — this param
        // is only honoured for org/system callers.
        Long vendorId = null;
        String vendorIdStr = allParams.get("vendorId");
        if (vendorIdStr != null && !vendorIdStr.isBlank()) {
            try { vendorId = Long.parseLong(vendorIdStr); } catch (NumberFormatException ignored) {}
        }
        // tenantId filter: SYSTEM-side callers drilling into one specific
        // tenant's users (e.g. the platform-admin "per-tenant, side-wise"
        // user management view). Only honoured for SYSTEM callers — org/
        // vendor/auditee/auditor callers are already locked to their own
        // tenant above and cannot use this to see another tenant's users.
        Long tenantId = null;
        String tenantIdStr = allParams.get("tenantId");
        if (tenantIdStr != null && !tenantIdStr.isBlank()) {
            try { tenantId = Long.parseLong(tenantIdStr); } catch (NumberFormatException ignored) {}
        }
        // HOME | GUEST — lets the engagement form ask for internal staff or for
        // external auditors invited from a firm, using one endpoint.
        // Only users who HOLD this permission in the tenant — e.g.
        // permission=audit:section:assign-auditee for the engagement owner
        // picker. Chooses people by what they may do, not by role or side.
        String permission = allParams.get("permission");
        if (permission != null && permission.isBlank()) permission = null;

        String membershipType = allParams.get("membershipType");
        if (membershipType != null && membershipType.isBlank()) membershipType = null;

        // Which audit firm. A client can have several invited at once, and
        // membershipType=GUEST alone returns all of their auditors in one list —
        // choosing the wrong one grants Firm A visibility into Firm B's
        // engagement.
        Long firmTenantId = null;
        String firmStr = allParams.get("firmTenantId");
        if (firmStr != null && !firmStr.isBlank()) {
            try { firmTenantId = Long.parseLong(firmStr); } catch (NumberFormatException ignored) {}
        }

        return ResponseEntity.ok(ApiResponse.success(
                userService.listUsers(utilityService.getpageDetails(allParams), side, noRoles,
                        vendorId, roleId, tenantId, membershipType, firmTenantId, permission)));
    }

    /**
     * Audit firms with at least one active auditor invited into this tenant.
     *
     * Feeds the firm picker on the engagement form, so an external lead auditor
     * is chosen firm-first rather than from a flat list where nothing says who
     * belongs to whom.
     *
     * Scoped to the CALLER's tenant — a client sees only the firms they have
     * invited, never the platform-wide list.
     */
    @GetMapping("/audit-firms")
    @Operation(summary = "Audit firms with active auditors in this organisation")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> listAuditFirms() {
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        if (tenantId == null) return ResponseEntity.ok(ApiResponse.success(List.of()));

        List<Map<String, Object>> firms = membershipRepository.findActiveFirmsForTenant(tenantId)
                .stream()
                .map(r -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("id",           r.firmTenantId());
                    m.put("name",         r.firmName());
                    m.put("auditorCount", r.auditorCount());
                    return m;
                })
                .toList();
        return ResponseEntity.ok(ApiResponse.success(firms));
    }

    // ── UPDATE ────────────────────────────────────────────────────
    @PutMapping("/{userId}")
    @Operation(summary = "Update user profile")
    public ResponseEntity<ApiResponse<UserResponse>> updateUser(
            @PathVariable Long userId,
            @Valid @RequestBody UserUpdateRequest request) {
        UserResponse user = userService.updateUser(userId, request);
        return ResponseEntity.ok(ApiResponse.success(user));
    }

    // ── DELETE ────────────────────────────────────────────────────
    @DeleteMapping("/{userId}")
    @Operation(summary = "Soft-delete a user")
    public ResponseEntity<ApiResponse<Void>> deleteUser(
            @PathVariable Long userId) {
        userService.deleteUser(userId);
        return ResponseEntity.ok(ApiResponse.success());
    }

    // ── SUSPEND ───────────────────────────────────────────────────
    @PatchMapping("/{userId}/suspend")
    @Operation(summary = "Suspend a user account — { reason } optional; needs USER_EDIT")
    public ResponseEntity<ApiResponse<Map<String, Object>>> suspendUser(
            @PathVariable Long userId,
            @RequestBody(required = false) Map<String, String> body) {
        var u = lifecycle.suspend(userId, body == null ? null : body.get("reason"));
        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "userId", u.getId(), "status", u.getStatus().name())));
    }

    @GetMapping("/{userId}/status-history")
    @Operation(summary = "Who suspended / reactivated this account, when and why")
    public ResponseEntity<ApiResponse<List<com.kashi.grc.usermanagement.domain.AccountStatusChange>>> statusHistory(
            @PathVariable Long userId) {
        return ResponseEntity.ok(ApiResponse.success(lifecycle.history(userId)));
    }

    // ── ORG OWNER ─────────────────────────────────────────────────

    @GetMapping("/owner")
    @Operation(summary = "The caller's organisation's Org Owner (user id)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> owner() {
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        Map<String, Object> out = new java.util.HashMap<>();
        out.put("ownerUserId", orgOwnerService.ownerOf(tenantId));
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    @PostMapping("/{userId}/make-owner")
    @Operation(summary = "Transfer ownership of the organisation to this person — current owner only")
    public ResponseEntity<ApiResponse<Map<String, Object>>> makeOwner(
            @PathVariable Long userId,
            @RequestBody(required = false) Map<String, String> body) {
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        return ResponseEntity.ok(ApiResponse.success(
                orgOwnerService.transfer(tenantId, userId, body == null ? null : body.get("reason"))));
    }

    // ── ACTIVATE ──────────────────────────────────────────────────
    @PatchMapping("/{userId}/activate")
    @Operation(summary = "Activate or reactivate a user account")
    public ResponseEntity<ApiResponse<UserResponse>> activateUser(
            @PathVariable Long userId) {
        UserResponse user = userService.activateUser(userId);
        return ResponseEntity.ok(ApiResponse.success(user));
    }

    @PatchMapping("/{userId}/status")
    @Operation(summary = "Change user lifecycle status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> updateStatus(
            @PathVariable Long userId,
            @Valid @RequestBody UserStatusRequest request) {
        return ResponseEntity.ok(ApiResponse.success(userService.updateStatus(userId, request)));
    }

    @GetMapping("/{userId}/responsibilities")
    @Operation(summary = "Get active assignments before deactivation")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getResponsibilities(
            @PathVariable Long userId,
            @RequestParam(defaultValue = "true") boolean includeDelegations) {
        return ResponseEntity.ok(ApiResponse.success(
                userService.getResponsibilities(userId, includeDelegations)));
    }

    @PostMapping("/{userId}/deactivate")
    @Operation(summary = "Deactivate user with responsibility reassignment")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deactivateUser(
            @PathVariable Long userId,
            @Valid @RequestBody UserDeactivateRequest request) {
        return ResponseEntity.ok(ApiResponse.success(userService.deactivateUser(userId, request)));
    }

    @PostMapping("/{userId}/reactivate")
    @Operation(summary = "Restore deactivated user")
    public ResponseEntity<ApiResponse<UserResponse>> reactivateUser(
            @PathVariable Long userId,
            @Valid @RequestBody UserReactivateRequest request) {
        return ResponseEntity.ok(ApiResponse.success(userService.reactivateUser(userId, request)));
    }

    @PutMapping("/password")
    @Operation(summary = "Change own password (authenticated user)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> changePassword(
            @Valid @RequestBody ChangePasswordRequest request) {
        return ResponseEntity.ok(ApiResponse.success(userService.changePassword(request)));
    }

    @GetMapping("/{userId}/access-summary")
    @Operation(summary = "Complete access profile for user")
    public ResponseEntity<ApiResponse<UserAccessSummary>> getAccessSummary(@PathVariable Long userId) {
        return ResponseEntity.ok(ApiResponse.success(userService.getAccessSummary(userId)));
    }

    @GetMapping("/{userId}/activity-log")
    @Operation(summary = "Retrieve user access history")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getActivityLog(
            @PathVariable Long userId,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestParam(required = false) String actionType,
            @RequestParam(defaultValue = "100") int limit) {
        return ResponseEntity.ok(ApiResponse.success(
                userService.getActivityLog(userId, startDate, endDate, actionType, limit)));
    }

    /** Save per-user UI preferences (app_theme, sidebar_theme) to user_attributes */
    @PatchMapping("/me/preferences")
    public ResponseEntity<ApiResponse<Void>> savePreferences(
            @RequestBody Map<String, String> prefs) {
        userService.savePreferences(prefs);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    /** Get per-user UI preferences from user_attributes */
    @GetMapping("/me/preferences")
    public ResponseEntity<ApiResponse<Map<String, String>>> getPreferences() {
        return ResponseEntity.ok(ApiResponse.success(userService.getPreferences()));
    }
}