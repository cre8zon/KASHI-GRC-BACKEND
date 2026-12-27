package com.kashi.grc.vendor.monitoring.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kashi.grc.vendor.library.service.PublicPageFetcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.net.ssl.*;
import java.io.InputStream;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.cert.X509Certificate;
import java.time.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The free public sources vendor monitoring reads, and the per-vendor checks.
 *
 *  Have I Been Pwned  the public breach catalogue (no key needed for the full
 *                     list), matched on the breached site's domain.
 *  CISA KEV           known exploited vulnerabilities, matched on the vendor
 *                     (vendorProject) name.
 *  TLS certificate    the vendor website's certificate dates — expiry.
 *  security.txt       the vendor's /.well-known/security.txt Expires field.
 *
 * The two catalogues are fetched at most every six hours and shared by every
 * organisation; the per-vendor checks go through PublicPageFetcher's
 * public-address rule.
 *
 * A paid ratings source (SecurityScorecard, UpGuard, BitSight) is a later
 * addition on the organisation's own key; it would add another reader here.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MonitoringFeeds {

    public static final String HIBP_URL = "https://haveibeenpwned.com/api/v3/breaches";
    public static final String KEV_URL  = "https://www.cisa.gov/sites/default/files/feeds/known_exploited_vulnerabilities.json";
    private static final Duration FEED_TTL = Duration.ofHours(6);
    private static final long MAX_FEED_BYTES = 30L * 1024 * 1024;
    private static final Pattern EXPIRES = Pattern.compile("(?im)^\\s*Expires\\s*:\\s*(\\S+)");

    private final ObjectMapper      mapper;
    private final PublicPageFetcher fetcher;

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(ProxySelector.getDefault())
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private volatile JsonNode breaches, kev;
    private volatile Instant breachesAt, kevAt;

    public synchronized JsonNode breaches() {
        if (breaches == null || breachesAt.isBefore(Instant.now().minus(FEED_TTL))) {
            JsonNode n = getJson(HIBP_URL);
            if (n != null && n.isArray()) { breaches = n; breachesAt = Instant.now(); }
        }
        return breaches;
    }

    public synchronized JsonNode kev() {
        if (kev == null || kevAt.isBefore(Instant.now().minus(FEED_TTL))) {
            JsonNode n = getJson(KEV_URL);
            if (n != null && n.path("vulnerabilities").isArray()) { kev = n; kevAt = Instant.now(); }
        }
        return kev;
    }

    /** The website certificate's expiry, read without trusting or sending anything; empty if unreachable. */
    public Optional<LocalDate> certificateExpiry(String host) {
        if (host == null || !PublicPageFetcher.allowed(URI.create("https://" + host + "/"))) return Optional.empty();
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new X509TrustManager() {
                // Inspection only: we read the certificate's dates and close the
                // connection. Nothing is sent over it, so not validating the chain
                // here is what lets an EXPIRED certificate be reported at all.
                public void checkClientTrusted(X509Certificate[] c, String a) { }
                public void checkServerTrusted(X509Certificate[] c, String a) { }
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, null);
            try (Socket raw = new Socket()) {
                raw.connect(new InetSocketAddress(host, 443), 8000);
                raw.setSoTimeout(8000);
                try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, 443, false)) {
                    SSLParameters p = s.getSSLParameters();
                    p.setServerNames(List.of(new SNIHostName(host)));
                    s.setSSLParameters(p);
                    s.startHandshake();
                    java.security.cert.Certificate[] chain = s.getSession().getPeerCertificates();
                    if (chain.length == 0 || !(chain[0] instanceof X509Certificate x)) return Optional.empty();
                    return Optional.of(x.getNotAfter().toInstant().atZone(ZoneOffset.UTC).toLocalDate());
                }
            }
        } catch (Exception e) {
            log.debug("[MONITORING] certificate check {} → {}", host, e.toString());
            return Optional.empty();
        }
    }

    /** security.txt Expires, when the file exists and states one. */
    public Optional<LocalDate> securityTxtExpiry(String host) {
        if (host == null) return Optional.empty();
        return fetcher.fetch("https://" + host + "/.well-known/security.txt").flatMap(p -> {
            Matcher m = EXPIRES.matcher(p.text());
            if (!m.find()) return Optional.empty();
            try {
                return Optional.of(OffsetDateTime.parse(m.group(1)).toLocalDate());
            } catch (Exception e) {
                try { return Optional.of(LocalDate.parse(m.group(1).substring(0, 10))); }
                catch (Exception ignored) { return Optional.empty(); }
            }
        });
    }

    private JsonNode getJson(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .header("Accept", "application/json")
                    // Have I Been Pwned refuses requests without a user agent.
                    .header("User-Agent", "KashiGuard-VendorMonitoring/1.0")
                    .GET().build();
            HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = res.body()) {
                if (res.statusCode() != 200) {
                    log.warn("[MONITORING] feed {} → HTTP {}", url, res.statusCode());
                    return null;
                }
                return mapper.readTree(new BoundedInputStream(in, MAX_FEED_BYTES));
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.warn("[MONITORING] feed {} failed: {}", url, e.toString());
            return null;
        }
    }

    /** Stops reading after {@code max} bytes, so a runaway response cannot exhaust memory. */
    private static final class BoundedInputStream extends java.io.FilterInputStream {
        private long left;
        BoundedInputStream(InputStream in, long max) { super(in); this.left = max; }
        @Override public int read() throws java.io.IOException {
            if (left <= 0) throw new java.io.IOException("feed larger than allowed");
            int b = super.read();
            if (b >= 0) left--;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
            if (left <= 0) throw new java.io.IOException("feed larger than allowed");
            int n = super.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }
}
