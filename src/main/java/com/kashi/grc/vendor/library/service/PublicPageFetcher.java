package com.kashi.grc.vendor.library.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a public web page for the Vendor Library's enrichment, safely.
 *
 * The address comes from a vendor's website, which a platform admin typed or
 * an onboarding created, so it is treated as untrusted:
 *  - http(s) only, standard ports only;
 *  - every host (and every redirect hop) must resolve to public addresses —
 *    loopback, private, link-local, carrier-grade NAT and multicast ranges are
 *    refused, so the fetch cannot be pointed at the platform's own network;
 *  - redirects are followed by hand (at most 3), each re-checked;
 *  - at most 1.5 MB is read, with short timeouts.
 */
@Slf4j
@Component
public class PublicPageFetcher {

    public record Page(String url, String title, String text, List<Link> links) {}
    public record Link(String url, String label) {}

    private static final int MAX_BYTES = 1_500_000;
    private static final int MAX_REDIRECTS = 3;

    private static final Pattern DROP  = Pattern.compile("(?is)<(script|style|noscript|svg|template)[^>]*>.*?</\\1>");
    private static final Pattern BREAK = Pattern.compile("(?i)<\\s*(br|/p|/div|/li|/h[1-6]|/tr|/section|/article)\\s*/?>");
    private static final Pattern TAG   = Pattern.compile("(?s)<[^>]+>");
    private static final Pattern TITLE = Pattern.compile("(?is)<title[^>]*>(.*?)</title>");
    private static final Pattern ANCHOR = Pattern.compile("(?is)<a\\s[^>]*?href\\s*=\\s*[\"']([^\"'#]+)[\"'][^>]*>(.*?)</a>");

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(ProxySelector.getDefault())
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    /** The page, or empty when it is not reachable, not HTML/text, or not allowed. */
    public Optional<Page> fetch(String address) {
        String current = address;
        try {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                URI uri = URI.create(current);
                if (!allowed(uri)) return Optional.empty();
                HttpRequest req = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(12))
                        .header("Accept", "text/html,text/plain;q=0.9")
                        .header("User-Agent", "KashiGuard-VendorLibrary/1.0 (+public facts check)")
                        .GET().build();
                HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                int code = res.statusCode();
                if (code >= 300 && code < 400) {
                    try (InputStream ignored = res.body()) { /* drain */ }
                    String loc = res.headers().firstValue("Location").orElse(null);
                    if (loc == null) return Optional.empty();
                    current = uri.resolve(loc).toString();
                    continue;
                }
                if (code != 200) {
                    try (InputStream ignored = res.body()) { /* drain */ }
                    return Optional.empty();
                }
                String type = res.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
                if (!type.isEmpty() && !type.contains("html") && !type.contains("text/plain")) {
                    try (InputStream ignored = res.body()) { /* drain */ }
                    return Optional.empty();
                }
                String html = read(res.body());
                return Optional.of(parse(uri, html));
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("[VENDOR-LIBRARY] fetch {} → {}", current, e.toString());
        }
        return Optional.empty();
    }

    // ── safety ────────────────────────────────────────────────────────────

    public static boolean allowed(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) return false;
        int port = uri.getPort();
        if (port != -1 && port != 80 && port != 443) return false;
        String host = uri.getHost();
        if (host == null || host.isBlank() || uri.getUserInfo() != null) return false;
        try {
            InetAddress[] all = InetAddress.getAllByName(host);
            if (all.length == 0) return false;
            for (InetAddress a : all) if (!isPublic(a)) return false;
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    static boolean isPublic(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) return false;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff;
            if (b0 == 0 || b0 == 10 || b0 == 127) return false;
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return false;       // carrier-grade NAT
            if (b0 == 169 && b1 == 254) return false;                    // link-local / cloud metadata
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return false;
            if (b0 == 192 && b1 == 168) return false;
            if (b0 >= 224) return false;
        } else {
            if ((b[0] & 0xfe) == 0xfc) return false;                     // fc00::/7 unique local
        }
        return true;
    }

    // ── parsing ───────────────────────────────────────────────────────────

    private static String read(InputStream in) throws java.io.IOException {
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) != -1) {
                int keep = Math.min(n, MAX_BYTES - total);
                out.write(buf, 0, keep);
                total += keep;
                if (total >= MAX_BYTES) break;
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    static Page parse(URI base, String html) {
        Matcher t = TITLE.matcher(html);
        String title = t.find() ? clean(t.group(1)) : null;
        List<Link> links = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Matcher a = ANCHOR.matcher(html);
        while (a.find() && links.size() < 400) {
            String href = a.group(1).trim();
            if (href.startsWith("mailto:") || href.startsWith("javascript:") || href.startsWith("tel:")) continue;
            try {
                String abs = base.resolve(href.replace(" ", "%20")).toString();
                if (seen.add(abs)) links.add(new Link(abs, clean(a.group(2))));
            } catch (IllegalArgumentException ignored) { }
        }
        String s = DROP.matcher(html).replaceAll(" ");
        s = BREAK.matcher(s).replaceAll("\n");
        s = TAG.matcher(s).replaceAll(" ");
        StringBuilder text = new StringBuilder();
        for (String line : decode(s).split("\n")) {
            String l = line.replaceAll("\\s+", " ").trim();
            if (!l.isEmpty()) text.append(l).append('\n');
        }
        return new Page(base.toString(), title, text.toString().trim(), links);
    }

    private static String clean(String s) {
        return decode(TAG.matcher(s).replaceAll(" ")).replaceAll("\\s+", " ").trim();
    }

    private static String decode(String s) {
        return s.replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }
}
