package com.kashi.grc.common.time;

import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.tenant.domain.Tenant;
import com.kashi.grc.tenant.repository.TenantRepository;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.usermanagement.repository.UserRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * My time zone, and my organisation's default.
 *
 *   GET /v1/me/time-zone
 *       { timeZone            the zone the app should use for me (resolved),
 *         userTimeZone        what I chose — null until set,
 *         organisationTimeZone the organisation default (resolved),
 *         canEditOrganisation  whether I may change that default }
 *   PUT /v1/me/time-zone                 { timeZone }   — mine; anyone, for themselves
 *   PUT /v1/me/organisation-time-zone    { timeZone }   — the organisation's; admins
 *
 * The app calls GET after sign-in. When userTimeZone is null it saves the
 * browser's zone with PUT, so nobody has to find a setting before times are
 * right; the setting is there for travellers and shared machines.
 */
@Slf4j
@RestController
@RequestMapping("/v1/me")
@Tag(name = "My time zone", description = "The zone times are shown in for me, and my organisation's default")
@RequiredArgsConstructor
public class MyTimeZoneController {

    /** Who may set the organisation's default — the same people who manage its roles. */
    private static final Set<String> ORG_EDITORS = Set.of("ROLE_MANAGE", "system:write");

    private final UtilityService   utilityService;
    private final UserRepository   userRepository;
    private final TenantRepository tenantRepository;
    private final TimeZoneService  zones;

    @GetMapping("/time-zone")
    @Operation(summary = "The zone times are shown in for me, and my organisation's default")
    @Transactional(readOnly = true)
    public ResponseEntity<ApiResponse<Map<String, Object>>> get() {
        return ResponseEntity.ok(ApiResponse.success(state(utilityService.getLoggedInDataContext())));
    }

    @PutMapping("/time-zone")
    @Operation(summary = "Set my time zone (an IANA name such as Asia/Kolkata)")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> setMine(@RequestBody Map<String, Object> body) {
        ZoneId z = required(body);
        User me = utilityService.getLoggedInDataContext();
        User u = userRepository.findById(me.getId())
                .orElseThrow(() -> new BusinessException("USER_NOT_FOUND", "Your account was not found", HttpStatus.NOT_FOUND));
        u.setTimezone(z.getId());
        userRepository.save(u);
        zones.evictUser(u.getId());
        log.info("[TIME-ZONE] User zone set | userId={} | zone={}", u.getId(), z.getId());
        return ResponseEntity.ok(ApiResponse.success(state(me, z.getId())));
    }

    @PutMapping("/organisation-time-zone")
    @PreAuthorize("hasAnyAuthority('ROLE_MANAGE','system:write')")
    @Operation(summary = "Set my organisation's default time zone")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> setOrganisation(@RequestBody Map<String, Object> body) {
        ZoneId z = required(body);
        User me = utilityService.getLoggedInDataContext();
        Tenant t = tenantRepository.findById(me.getTenantId())
                .orElseThrow(() -> new BusinessException("TENANT_NOT_FOUND", "Your organisation was not found", HttpStatus.NOT_FOUND));
        t.setTimeZone(z.getId());
        tenantRepository.save(t);
        zones.evictTenant(t.getId());
        log.info("[TIME-ZONE] Organisation zone set | tenantId={} | zone={} | by={}", t.getId(), z.getId(), me.getId());
        return ResponseEntity.ok(ApiResponse.success(state(me)));
    }

    private Map<String, Object> state(User me) {
        String mine = userRepository.findById(me.getId()).map(User::getTimezone).orElse(null);
        return state(me, mine);
    }

    private Map<String, Object> state(User me, String mine) {
        ZoneId own = TimeZoneService.parse(mine);
        ZoneId org = zones.forTenant(me.getTenantId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("timeZone", (own != null ? own : org).getId());
        out.put("userTimeZone", own == null ? null : own.getId());
        out.put("organisationTimeZone", org.getId());
        out.put("canEditOrganisation", canEditOrganisation());
        return out;
    }

    private static boolean canEditOrganisation() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return false;
        for (GrantedAuthority a : auth.getAuthorities()) if (ORG_EDITORS.contains(a.getAuthority())) return true;
        return false;
    }

    private static ZoneId required(Map<String, Object> body) {
        ZoneId z = TimeZoneService.parse(body == null || body.get("timeZone") == null ? null : body.get("timeZone").toString());
        if (z == null) throw new BusinessException("TIME_ZONE_INVALID", "Not a time zone — use a name like Asia/Kolkata", HttpStatus.BAD_REQUEST);
        return z;
    }
}
