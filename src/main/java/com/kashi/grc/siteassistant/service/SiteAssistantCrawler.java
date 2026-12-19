package com.kashi.grc.siteassistant.service;

import com.kashi.grc.siteassistant.dto.SiteChatDtos.SyncPage;
import com.kashi.grc.siteassistant.dto.SiteChatDtos.SyncRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps the website assistant's pages up to date on its own.
 *
 * Before this, pages reached the assistant only when someone ran
 * `npm run assistant:sync` after a website deploy. Forgotten once — or run
 * against one backend while another served the chat, or followed by a
 * restart that dropped the queued embedding jobs — and the assistant said
 * "the sources do not contain…" to everything, with nothing in the panel
 * saying why.
 *
 * Now the backend reads the website itself, the way a search engine does:
 * the live sitemap, then each page's server-rendered HTML, the text of its
 * <main>. Same rules as the npm script (it stays, for an immediate sync on
 * deploy). Then SiteAssistantIndexer.syncPages, which re-embeds only text
 * that changed or was never indexed — so an hourly run costs a few dozen
 * page fetches and nothing else, and a page whose indexing was lost is
 * simply indexed on the next run. Self-healing, no human step.
 *
 * Runs: hourly (kashi.site-assistant.crawl-cron), two minutes after start-up,
 * and from "Sync website now" in Enquiries → Unanswered questions.
 *
 * Safe on a bad run: pages are retired (removed from the assistant) only
 * when the sitemap was read and at least 80% of its pages came back. A site
 * that is down, half-deployed or rate-limiting changes nothing.
 *
 * Several backend instances may each run it; it is idempotent (unchanged
 * text is skipped before any embedding call).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SiteAssistantCrawler {

    /** Same as tools/sync-assistant.mjs: posts are indexed on publish; sample dashboards are not facts. */
    private static final List<Pattern> SKIP = List.of(
            Pattern.compile("^/blog(/|$)"), Pattern.compile("^/glossary(/|$)"), Pattern.compile("^/compare(/|$)"),
            Pattern.compile("^/resources(/|$)"), Pattern.compile("^/authors(/|$)"), Pattern.compile("^/dashboard(/|$)"),
            Pattern.compile("^/demo/thank-you"), Pattern.compile("^/sitemap$"));

    private static final Pattern LOC      = Pattern.compile("<loc>\\s*([^<\\s]+)\\s*</loc>", Pattern.CASE_INSENSITIVE);
    private static final Pattern MAIN     = Pattern.compile("<main\\b[^>]*>([\\s\\S]*?)</main>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE    = Pattern.compile("<title\\b[^>]*>([^<]+)</title>", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOINDEX  = Pattern.compile("<meta\\b(?=[^>]*\\bname=\"robots\")(?=[^>]*\\bnoindex)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DROP     = Pattern.compile("<(script|style|svg|noscript|template|nav)\\b[\\s\\S]*?</\\1>", Pattern.CASE_INSENSITIVE);
    private static final Pattern BREAKS   = Pattern.compile("<(br|/p|/div|/li|/h[1-6]|/tr|/section|/article)\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern LI       = Pattern.compile("<li\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG      = Pattern.compile("<[^>]+>");
    private static final Pattern NUM_ENT  = Pattern.compile("&#(\\d+);");
    private static final int MAX_PAGES = 400;

    private final SiteAssistantIndexer indexer;

    @Value("${kashi.site-assistant.site-url:https://www.kashiguard.com}")
    private String siteUrl;

    /** Where to read the site from, if not site-url — e.g. http://localhost:5174 when developing. */
    @Value("${kashi.site-assistant.crawl-url:}")
    private String crawlUrl;

    @Value("${kashi.site-assistant.crawl-enabled:true}")
    private boolean crawlEnabled;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Map<String, Object> lastRun = Map.of();

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(ProxySelector.getDefault())
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    // ── triggers ─────────────────────────────────────────────────────────────

    @Scheduled(cron = "${kashi.site-assistant.crawl-cron:0 40 * * * *}")
    public void hourly() {
        if (crawlEnabled) crawl("schedule");
    }

    /** Shortly after start-up, so a fresh deploy (or a restart that lost queued jobs) heals itself. */
    @org.springframework.context.event.EventListener(ApplicationReadyEvent.class)
    public void afterStartup() {
        if (!crawlEnabled) return;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(Duration.ofMinutes(2).toMillis());
                crawl("startup");
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "site-assistant-first-crawl");
        t.setDaemon(true);
        t.start();
    }

    /** The last run, for the status panel. */
    public Map<String, Object> lastRun() {
        Map<String, Object> m = new LinkedHashMap<>(lastRun);
        m.put("source", base());
        m.put("automatic", crawlEnabled);
        m.put("running", running.get());
        return m;
    }

    // ── the crawl ────────────────────────────────────────────────────────────

    /** Read the site and sync its pages. One at a time; a second call while running returns at once. */
    public Map<String, Object> crawl(String trigger) {
        if (!running.compareAndSet(false, true)) {
            return Map.of("started", false, "reason", "a sync is already running");
        }
        String base = base();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("trigger", trigger);
        result.put("at", LocalDateTime.now());
        try {
            String sitemap = get(base + "/sitemap.xml", 20);
            if (sitemap == null) {
                result.put("ok", false);
                result.put("error", "could not read " + base + "/sitemap.xml");
                log.warn("[SITE-ASSISTANT] auto-sync: no sitemap at {} — nothing changed", base);
                return result;
            }
            List<String> paths = new ArrayList<>();
            Matcher m = LOC.matcher(sitemap);
            while (m.find() && paths.size() < MAX_PAGES) {
                String path = pathOf(m.group(1).replace("&amp;", "&"));
                if (path == null || SKIP.stream().anyMatch(p -> p.matcher(path).find()) || paths.contains(path)) continue;
                paths.add(path);
            }

            List<SyncPage> pages = new ArrayList<>();
            int fetched = 0;
            for (String path : paths) {
                String html = get(base + path, 20);
                if (html == null) continue;
                fetched++;
                if (NOINDEX.matcher(html).find()) continue;
                String text = mainText(html);
                if (text.length() < 40) continue;
                Matcher t = TITLE.matcher(html);
                String title = t.find() ? decode(t.group(1)).trim() : path;
                pages.add(new SyncPage(path, title.isBlank() ? path : title, text));
            }

            // Retire missing pages only on a complete, healthy read.
            boolean complete = !paths.isEmpty() && fetched >= Math.ceil(paths.size() * 0.8);
            Map<String, Object> synced = pages.isEmpty() ? Map.of() : indexer.syncPages(new SyncRequest(pages, complete));
            result.put("ok", !pages.isEmpty());
            result.put("inSitemap", paths.size());
            result.put("fetched", fetched);
            result.put("pages", pages.size());
            result.putAll(synced);
            log.info("[SITE-ASSISTANT] auto-sync ({}) from {} | sitemap={} fetched={} pages={} complete={} {}",
                    trigger, base, paths.size(), fetched, pages.size(), complete, synced);
            return result;
        } catch (Exception e) {
            result.put("ok", false);
            result.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            log.error("[SITE-ASSISTANT] auto-sync ({}) failed: {}", trigger, e.toString());
            return result;
        } finally {
            lastRun = Collections.unmodifiableMap(new LinkedHashMap<>(result));
            running.set(false);
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private String base() {
        String b = crawlUrl != null && !crawlUrl.isBlank() ? crawlUrl : siteUrl;
        return b == null ? "" : b.trim().replaceAll("/+$", "");
    }

    /**
     * The path of a sitemap URL. The sitemap names the public domain even
     * when the site runs elsewhere (localhost), so only the path is kept and
     * fetched from our own base — never an arbitrary host.
     */
    private static String pathOf(String loc) {
        try {
            URI u = URI.create(loc.trim());
            String p = u.getRawPath();
            if (p == null || p.isBlank()) p = "/";
            return p.length() > 1 ? p.replaceAll("/+$", "") : p;
        } catch (Exception e) {
            return null;
        }
    }

    private String get(String url, int timeoutSeconds) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Accept", "text/html,application/xml;q=0.9")
                    .header("User-Agent", "KashiGuard-SiteAssistant/1.0 (+page sync)")
                    .GET().build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() != 200) {
                log.debug("[SITE-ASSISTANT] auto-sync: {} → HTTP {}", url, res.statusCode());
                return null;
            }
            return res.body();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.debug("[SITE-ASSISTANT] auto-sync: {} → {}", url, e.toString());
            return null;
        }
    }

    /** Readable text of the page's <main>, as tools/sync-assistant.mjs does it. */
    static String mainText(String html) {
        Matcher m = MAIN.matcher(html);
        if (!m.find()) return "";
        String s = DROP.matcher(m.group(1)).replaceAll(" ");
        s = BREAKS.matcher(s).replaceAll("\n");
        s = LI.matcher(s).replaceAll("\n- ");
        s = TAG.matcher(s).replaceAll(" ");
        s = decode(s);
        StringBuilder out = new StringBuilder();
        for (String line : s.split("\n")) {
            String l = line.replaceAll("\\s+", " ").trim();
            if (!l.isEmpty()) out.append(l).append('\n');
        }
        return out.toString().trim();
    }

    private static String decode(String s) {
        String r = s.replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#x27;", "'").replace("&#39;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
        Matcher m = NUM_ENT.matcher(r);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            String rep;
            try { rep = new String(Character.toChars(Integer.parseInt(m.group(1)))); }
            catch (Exception e) { rep = " "; }
            m.appendReplacement(b, Matcher.quoteReplacement(rep));
        }
        m.appendTail(b);
        return b.toString();
    }
}