package com.kashi.grc.common.time;

import com.kashi.grc.tenant.domain.Tenant;
import com.kashi.grc.tenant.repository.TenantRepository;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.usermanagement.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whose clock a time is shown on — one answer for the whole platform.
 *
 * ── THE RULE ──────────────────────────────────────────────────────────────
 *
 *   Stored:  every timestamp is UTC (the server's zone, app.time-zone=UTC).
 *            That never changes and must not: UTC is unambiguous, sortable and
 *            the same on every server.
 *   Shown:   in the READER's zone —
 *              1. the person's own (users.timezone), else
 *              2. their organisation's (tenants.time_zone), else
 *              3. the platform default (app.default-time-zone, Asia/Kolkata).
 *   Fired:   "every morning" jobs run at that hour in each organisation's
 *            zone, not at that hour of UTC (08:00 UTC is 13:30 in India).
 *
 * Every earlier time bug was one of these three mixed up: a wall-clock time
 * saved without its zone, a UTC time printed as if it were local, or a job
 * scheduled on the server's clock.
 *
 * Lookups are cached for five minutes: a notification fan-out asks once per
 * recipient, and a person changes their zone rarely. Saving a zone through
 * this service clears its own entry at once.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TimeZoneService {

    private final UserRepository   userRepository;
    private final TenantRepository tenantRepository;

    @Value("${app.default-time-zone:Asia/Kolkata}")
    private String platformDefault;

    private static final long TTL_MS = 5 * 60_000L;
    private record Cached(ZoneId zone, long at) {}
    private final Map<Long, Cached> users = new ConcurrentHashMap<>();
    private final Map<Long, Cached> tenants = new ConcurrentHashMap<>();

    /** A valid IANA zone, or null. "UTC", "Asia/Kolkata", "America/New_York" … */
    public static ZoneId parse(String id) {
        if (id == null || id.isBlank()) return null;
        try { return ZoneId.of(id.trim()); } catch (Exception e) { return null; }
    }

    public ZoneId platformDefault() {
        ZoneId z = parse(platformDefault);
        return z != null ? z : ZoneId.of("Asia/Kolkata");
    }

    /** The organisation's zone (or the platform default). */
    public ZoneId forTenant(Long tenantId) {
        if (tenantId == null) return platformDefault();
        Cached c = tenants.get(tenantId);
        if (c != null && System.currentTimeMillis() - c.at() < TTL_MS) return c.zone();
        ZoneId z = tenantRepository.findById(tenantId).map(Tenant::getTimeZone).map(TimeZoneService::parse).orElse(null);
        if (z == null) z = platformDefault();
        tenants.put(tenantId, new Cached(z, System.currentTimeMillis()));
        return z;
    }

    /** The person's zone: their own, else their organisation's, else the default. */
    public ZoneId forUser(Long userId) {
        if (userId == null) return platformDefault();
        Cached c = users.get(userId);
        if (c != null && System.currentTimeMillis() - c.at() < TTL_MS) return c.zone();
        User u = userRepository.findById(userId).orElse(null);
        ZoneId z = u == null ? null : parse(u.getTimezone());
        if (z == null) z = forTenant(u == null ? null : u.getTenantId());
        users.put(userId, new Cached(z, System.currentTimeMillis()));
        return z;
    }

    /** Forget a cached answer — after a person or organisation saves a new zone. */
    public void evictUser(Long userId)     { if (userId != null) users.remove(userId); }
    public void evictTenant(Long tenantId) { if (tenantId != null) { tenants.remove(tenantId); users.clear(); } }

    /** A stored (UTC) timestamp as the wall-clock time in a zone. */
    public static ZonedDateTime inZone(LocalDateTime utc, ZoneId zone) {
        return utc == null ? null : utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone);
    }

    /** An organisation where it is a given hour right now, with its zone and its date. */
    public record LocalHour(Long tenantId, ZoneId zone, java.time.LocalDate today) {}

    /**
     * The organisations where it is now {@code hour} o'clock, local time. A job
     * that should run "every morning at 8" runs hourly and asks this — so it
     * reaches each organisation at 8 in ITS zone, once a day.
     */
    public java.util.List<LocalHour> tenantsAtHour(int hour) {
        java.util.List<LocalHour> out = new java.util.ArrayList<>();
        for (Tenant t : tenantRepository.findAll()) {
            ZoneId z = parse(t.getTimeZone());
            if (z == null) z = platformDefault();
            ZonedDateTime now = ZonedDateTime.now(z);
            if (now.getHour() == hour) out.add(new LocalHour(t.getId(), z, now.toLocalDate()));
        }
        return out;
    }

    /** Midnight of a date in a zone, as the UTC wall-clock time stored in the database. */
    public static LocalDateTime startOfDayUtc(java.time.LocalDate d, ZoneId zone) {
        return d.atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    /** "Now" in an organisation's zone — what "today" and "08:00" mean there. */
    public ZonedDateTime nowIn(Long tenantId) {
        return ZonedDateTime.now(forTenant(tenantId));
    }
}
