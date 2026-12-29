package com.kashi.grc.vendor.monitoring.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;

/**
 * Reads one vendor's security rating from the organisation's own ratings
 * subscription, by the vendor's website domain.
 *
 *  SECURITYSCORECARD  GET https://api.securityscorecard.io/companies/{domain}
 *                     Authorization: Token {key}. Score 0–100, grade A–F.
 *                     SecurityScorecard only returns companies that are in one
 *                     of the subscriber's portfolios.
 *  UPGUARD            GET https://cyber-risk.upguard.com/api/public/vendor?hostname={domain}
 *                     Authorization: {key}. Score 0–950; the grade is derived
 *                     from UpGuard's bands. start_monitoring is NOT set, so a
 *                     lookup never adds the vendor to the customer's UpGuard
 *                     watch-list (which counts against their licence).
 *
 * Read-only. The key goes only to the provider's own host.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RatingsProviderClient {

    public record Rating(BigDecimal score, String grade, int scaleMax, String profileUrl) {}

    /** Thrown for answers that say the key itself is wrong — stop the run, tell the person. */
    public static class KeyRejectedException extends RuntimeException {
        public KeyRejectedException(String m) { super(m); }
    }

    private final ObjectMapper mapper;

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(ProxySelector.getDefault())
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /** Empty when the provider has no rating for the domain (not in a portfolio, unknown host). */
    public Optional<Rating> rating(String provider, String apiKey, String domain) {
        if (domain == null || apiKey == null || apiKey.isBlank()) return Optional.empty();
        return switch (provider == null ? "" : provider.toUpperCase(Locale.ROOT)) {
            case "SECURITYSCORECARD" -> securityScorecard(apiKey, domain);
            case "UPGUARD"           -> upGuard(apiKey, domain);
            default                  -> Optional.empty();
        };
    }

    private Optional<Rating> securityScorecard(String key, String domain) {
        JsonNode n = get("https://api.securityscorecard.io/companies/" + URLEncoder.encode(domain, StandardCharsets.UTF_8),
                "Token " + key);
        if (n == null || !n.hasNonNull("score")) return Optional.empty();
        BigDecimal score = new BigDecimal(n.get("score").asText());
        String grade = n.hasNonNull("grade") ? n.get("grade").asText() : grade100(score.doubleValue());
        return Optional.of(new Rating(score, grade, 100,
                "https://platform.securityscorecard.io/#/scorecard/" + domain + "/"));
    }

    private Optional<Rating> upGuard(String key, String domain) {
        JsonNode n = get("https://cyber-risk.upguard.com/api/public/vendor?hostname="
                + URLEncoder.encode(domain, StandardCharsets.UTF_8), key);
        if (n == null) return Optional.empty();
        JsonNode s = n.hasNonNull("score") ? n.get("score") : n.path("automatedScore");
        if (s.isMissingNode() || s.isNull() || !s.isNumber()) return Optional.empty();
        double v = s.asDouble();
        String grade = v >= 801 ? "A" : v >= 601 ? "B" : v >= 401 ? "C" : v >= 201 ? "D" : "F";
        return Optional.of(new Rating(BigDecimal.valueOf(v), grade, 950,
                "https://cyber-risk.upguard.com/vendors"));
    }

    private JsonNode get(String url, String authorization) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/json")
                    .header("Authorization", authorization)
                    .GET().build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            int code = res.statusCode();
            if (code == 401 || code == 403) throw new KeyRejectedException("the provider refused the API key (HTTP " + code + ")");
            if (code == 429) throw new KeyRejectedException("the provider's rate limit was reached — try again later");
            if (code != 200) return null;                                // 404: not rated / not in a portfolio
            String body = res.body();
            return body == null || body.length() > 2_000_000 ? null : mapper.readTree(body);
        } catch (KeyRejectedException e) {
            throw e;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.debug("[RATINGS] {} → {}", url.replaceAll("\\?.*", ""), e.toString());
            return null;
        }
    }

    /** SecurityScorecard's letter bands, for a response that carries only the number. */
    static String grade100(double s) {
        return s >= 90 ? "A" : s >= 80 ? "B" : s >= 70 ? "C" : s >= 60 ? "D" : "F";
    }
}
