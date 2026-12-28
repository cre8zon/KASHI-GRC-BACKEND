package com.kashi.grc.common.config.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Say "busy" instead of going silent (QA test report, 26 Dec: finding F-01).
 *
 * At 25 virtual users the server stopped answering for up to 15 minutes and
 * never returned an error. Whatever the root cause turns out to be, a server
 * that is full must answer quickly with 503 + Retry-After so clients (and the
 * UI) can back off and retry, rather than hold a connection for minutes.
 *
 * HOW: at most {@code kashi.http.max-concurrent} requests run at once. A request
 * that arrives when all slots are taken waits up to
 * {@code kashi.http.queue-wait-ms} for one; if none frees up it gets
 * 503 SERVER_BUSY immediately. Every request that does run is untouched.
 *
 * WHY THESE DEFAULTS: the database pool has 20 connections and Hikari gives up
 * after 8 s, so letting hundreds of requests pile up behind it only turns a
 * short queue into a wall of timeouts. 40 lets twice the pool size be in
 * flight (many requests are cache hits that never touch the DB); the report
 * measured about 11 in flight at 20 users and 14 at 25, so normal traffic is
 * nowhere near the limit. Both are properties — tune them from metrics, not
 * guesswork. Set max-concurrent to 0 to switch the filter off.
 *
 * ORDER: just after the Spring Security chain, so CORS headers are already on
 * the response (a 503 without them shows in the browser as a CORS error) and
 * unauthenticated calls are refused before they take a slot.
 *
 * EXCLUDED: health checks (they must keep answering so a full server is not
 * mistaken for a dead one), actuator/metrics (needed to diagnose exactly this),
 * and WebSocket / SockJS / event-stream connections, which are long-lived by
 * design and would otherwise hold a slot for their whole life.
 */
@Slf4j
@Component
@Order(SecurityProperties.DEFAULT_FILTER_ORDER + 10)
public class LoadSheddingFilter extends OncePerRequestFilter {

    private final int       maxConcurrent;
    private final long      queueWaitMs;
    private final Semaphore slots;

    private final AtomicLong rejected      = new AtomicLong();
    private final AtomicLong lastWarnAtMs  = new AtomicLong();

    public LoadSheddingFilter(
            @Value("${kashi.http.max-concurrent:40}") int maxConcurrent,
            @Value("${kashi.http.queue-wait-ms:3000}") long queueWaitMs) {
        this.maxConcurrent = Math.max(0, maxConcurrent);
        this.queueWaitMs   = Math.max(0, queueWaitMs);
        this.slots         = new Semaphore(Math.max(1, this.maxConcurrent), true);
        log.info("[LOAD-SHED] max concurrent requests={} queueWait={}ms{}",
                this.maxConcurrent, this.queueWaitMs, this.maxConcurrent == 0 ? " (disabled)" : "");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (maxConcurrent == 0) return true;
        String path = request.getRequestURI();
        if (path == null) return false;
        if (path.startsWith("/v1/health") || path.startsWith("/actuator")) return true;
        if (path.startsWith("/ws")) return true;
        String accept = request.getHeader("Accept");
        if (accept != null && accept.contains("text/event-stream")) return true;
        return "websocket".equalsIgnoreCase(request.getHeader("Upgrade"));
    }

    /** Async dispatches re-enter the chain; the slot was taken (and released) on the first pass. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return true;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        boolean acquired;
        try {
            acquired = slots.tryAcquire(queueWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }

        if (!acquired) {
            refuse(request, response);
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            slots.release();
        }
    }

    private void refuse(HttpServletRequest request, HttpServletResponse response) throws IOException {
        long n   = rejected.incrementAndGet();
        long now = System.currentTimeMillis();
        long last = lastWarnAtMs.get();
        // At most one log line every 10 s — a busy server must not also flood its log.
        if (now - last > 10_000 && lastWarnAtMs.compareAndSet(last, now)) {
            log.warn("[LOAD-SHED] Server busy — refused {} {} | inFlight={} | totalRefused={}",
                    request.getMethod(), request.getRequestURI(), maxConcurrent - slots.availablePermits(), n);
        }
        if (response.isCommitted()) return;
        response.setStatus(503);
        response.setHeader("Retry-After", "5");
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        // Same envelope as ApiResponse.error(...) so the UI's error handling reads it.
        response.getWriter().write("{\"status\":\"ERROR\",\"error\":{\"code\":\"SERVER_BUSY\","
                + "\"message\":\"The server is busy. Please try again in a few seconds.\"}}");
    }

    /** Requests running right now — for logs and diagnostics. */
    public int inFlight() {
        return maxConcurrent - slots.availablePermits();
    }

    /** Requests refused with 503 since start-up. */
    public long refusedTotal() {
        return rejected.get();
    }
}
