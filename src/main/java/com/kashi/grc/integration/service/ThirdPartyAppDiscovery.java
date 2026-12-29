package com.kashi.grc.integration.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kashi.grc.integration.domain.IntegrationConfig;
import com.kashi.grc.integration.repository.IntegrationConfigRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Third-party apps people in an organisation have connected to their work
 * accounts — the raw material for vendor (shadow IT / shadow AI) discovery.
 *
 * Read-only, through the organisation's existing connectors:
 *
 *  GOOGLE_WORKSPACE  Admin SDK Directory: users.list, then each user's OAuth
 *                    tokens (users.tokens.list). Needs the delegation to
 *                    include admin.directory.user.security as well as
 *                    admin.directory.user.readonly.
 *  MICROSOFT         Graph servicePrincipals tagged
 *                    WindowsAzureActiveDirectoryIntegratedApp — enterprise
 *                    apps users or admins consented to. Needs the
 *                    Application.Read.All application permission.
 *
 * Microsoft's own first-party apps and Google-native/anonymous tokens are
 * left out: they are the platform, not third parties.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ThirdPartyAppDiscovery {

    /**
     * allUsers: an administrator consented for the whole organisation, so
     * everyone can use it (Microsoft "AllPrincipals" consent) — userCount is
     * then the people individually assigned or consenting on top of that.
     */
    public record DiscoveredApp(String source, String externalId, String name, String domain,
                                int userCount, Set<String> scopes, String publisher, boolean allUsers) {

        public DiscoveredApp(String source, String externalId, String name, String domain,
                             int userCount, Set<String> scopes, String publisher) {
            this(source, externalId, name, domain, userCount, scopes, publisher, false);
        }
    }

    public record Result(List<DiscoveredApp> apps, List<String> sourcesRead, List<String> errors) {}

    private static final int MAX_GOOGLE_USERS = 2000;
    /** Usage is read per app (two calls each); beyond this many apps the rest are listed without counts. */
    private static final int MAX_MICROSOFT_USAGE_APPS = 500;
    private static final Set<String> MICROSOFT_TENANTS = Set.of(
            "f8cdef31-a31e-4b4a-93e4-5f571e91255a",   // Microsoft Services
            "72f988bf-86f1-41af-91ab-2d7cd011db47");  // Microsoft corporate

    private final IntegrationConfigRepository configRepository;
    private final RestTemplate                restTemplate;
    private final ObjectMapper                objectMapper;

    /** Which discovery sources the organisation has connected and switched on. */
    public List<String> connectedSources(Long tenantId) {
        List<String> out = new ArrayList<>();
        for (String key : List.of("GOOGLE_WORKSPACE", "MICROSOFT")) {
            configRepository.findByTenantIdAndIntegrationKey(tenantId, key)
                    .filter(IntegrationConfig::isActive)
                    .filter(c -> c.getAuthConfig() != null && !c.getAuthConfig().isBlank())
                    .ifPresent(c -> out.add(key));
        }
        return out;
    }

    public Result discover(Long tenantId) {
        List<DiscoveredApp> apps = new ArrayList<>();
        List<String> read = new ArrayList<>(), errors = new ArrayList<>();
        for (String key : connectedSources(tenantId)) {
            IntegrationConfig c = configRepository.findByTenantIdAndIntegrationKey(tenantId, key).orElseThrow();
            try {
                JsonNode auth = objectMapper.readTree(c.getAuthConfig());
                apps.addAll("GOOGLE_WORKSPACE".equals(key) ? google(auth) : microsoft(auth));
                read.add(key);
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                log.warn("[DISCOVERY] tenant={} | {} failed: {}", tenantId, key, msg);
                errors.add(key + ": " + (msg.length() > 300 ? msg.substring(0, 300) : msg));
            }
        }
        return new Result(apps, read, errors);
    }

    // ── Google Workspace ──────────────────────────────────────────────────

    private List<DiscoveredApp> google(JsonNode auth) {
        String customer = auth.path("customerId").asText("my_customer");
        String token = GoogleWorkspaceAuth.accessToken(auth, restTemplate,
                GoogleWorkspaceAuth.USER_READONLY_SCOPE + " " + GoogleWorkspaceAuth.USER_SECURITY_SCOPE);
        HttpEntity<Void> req = GoogleWorkspaceAuth.authGet(token);

        List<String> users = new ArrayList<>();
        String pageToken = null;
        int pages = 0;
        do {
            String url = GoogleWorkspaceAuth.DIR_BASE + "/users?customer=" + customer
                    + "&maxResults=500&viewType=admin_view&fields=users(primaryEmail,suspended),nextPageToken"
                    + (pageToken != null ? "&pageToken=" + pageToken : "");
            JsonNode body = restTemplate.exchange(url, HttpMethod.GET, req, JsonNode.class).getBody();
            if (body == null) break;
            for (JsonNode u : body.path("users")) {
                if (!u.path("suspended").asBoolean(false)) users.add(u.path("primaryEmail").asText());
            }
            pageToken = body.hasNonNull("nextPageToken") ? body.get("nextPageToken").asText() : null;
        } while (pageToken != null && ++pages < 10 && users.size() < MAX_GOOGLE_USERS);

        Map<String, String> names = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        Map<String, Set<String>> scopes = new HashMap<>();
        for (String email : users) {
            if (email == null || email.isBlank()) continue;
            JsonNode body;
            try {
                ResponseEntity<JsonNode> r = restTemplate.exchange(
                        GoogleWorkspaceAuth.DIR_BASE + "/users/" + URLEncoder.encode(email, StandardCharsets.UTF_8) + "/tokens",
                        HttpMethod.GET, req, JsonNode.class);
                body = r.getBody();
            } catch (Exception e) {
                continue;                                    // one user's tokens failing is not the scan failing
            }
            if (body == null) continue;
            for (JsonNode t : body.path("items")) {
                if (t.path("anonymous").asBoolean(false)) continue;
                String id = t.path("clientId").asText("");
                if (id.isEmpty()) continue;
                names.putIfAbsent(id, t.path("displayText").asText(id));
                counts.merge(id, 1, Integer::sum);
                Set<String> s = scopes.computeIfAbsent(id, k -> new TreeSet<>());
                for (JsonNode sc : t.path("scopes")) if (s.size() < 40) s.add(sc.asText());
            }
        }
        List<DiscoveredApp> out = new ArrayList<>();
        for (String id : names.keySet()) {
            out.add(new DiscoveredApp("GOOGLE_WORKSPACE", id, names.get(id), null,
                    counts.getOrDefault(id, 0), scopes.getOrDefault(id, Set.of()), null));
        }
        return out;
    }

    // ── Microsoft Entra ID ────────────────────────────────────────────────

    private List<DiscoveredApp> microsoft(JsonNode auth) {
        String token = MicrosoftGraphAuth.accessToken(auth, restTemplate);
        HttpEntity<Void> req = MicrosoftGraphAuth.authGet(token);
        String url = MicrosoftGraphAuth.GRAPH_BASE + "/servicePrincipals?$top=999"
                + "&$filter=" + URLEncoder.encode("tags/any(t:t eq 'WindowsAzureActiveDirectoryIntegratedApp')", StandardCharsets.UTF_8)
                + "&$select=id,appId,displayName,appOwnerOrganizationId,homepage,publisherName,verifiedPublisher,info";
        List<DiscoveredApp> out = new ArrayList<>();
        int pages = 0, withUsage = 0;
        boolean grantsReadable = true;
        while (url != null && pages++ < 20) {
            JsonNode body = restTemplate.exchange(URI.create(url), HttpMethod.GET, req, JsonNode.class).getBody();
            if (body == null) break;
            for (JsonNode sp : body.path("value")) {
                if (MICROSOFT_TENANTS.contains(sp.path("appOwnerOrganizationId").asText(""))) continue;
                String home = firstNonBlank(sp.path("homepage").asText(null),
                        sp.path("info").path("marketingUrl").asText(null));
                String publisher = firstNonBlank(sp.path("verifiedPublisher").path("displayName").asText(null),
                        sp.path("publisherName").asText(null));
                // Who uses it: people assigned to the app, and people (or the whole
                // organisation) who consented to its delegated permissions.
                Set<String> users = new HashSet<>();
                Set<String> scopes = new TreeSet<>();
                boolean allUsers = false;
                String spId = sp.path("id").asText("");
                if (!spId.isEmpty() && withUsage < MAX_MICROSOFT_USAGE_APPS) {
                    withUsage++;
                    try {
                        for (JsonNode a : pagedValues(MicrosoftGraphAuth.GRAPH_BASE + "/servicePrincipals/" + spId
                                + "/appRoleAssignedTo?$top=999&$select=principalId,principalType", req)) {
                            if ("User".equalsIgnoreCase(a.path("principalType").asText())) users.add(a.path("principalId").asText());
                        }
                    } catch (Exception ignored) { /* listed without assignments */ }
                    if (grantsReadable) {
                        try {
                            String filter = URLEncoder.encode("clientId eq '" + spId + "'", StandardCharsets.UTF_8);
                            for (JsonNode g : pagedValues(MicrosoftGraphAuth.GRAPH_BASE
                                    + "/oauth2PermissionGrants?$top=999&$filter=" + filter, req)) {
                                if ("AllPrincipals".equalsIgnoreCase(g.path("consentType").asText())) allUsers = true;
                                else if (g.hasNonNull("principalId")) users.add(g.path("principalId").asText());
                                for (String sc : g.path("scope").asText("").trim().split("\\s+")) {
                                    if (!sc.isBlank() && scopes.size() < 40) scopes.add(sc);
                                }
                            }
                        } catch (org.springframework.web.client.HttpClientErrorException.Forbidden e) {
                            // DelegatedPermissionGrant.Read.All not granted: carry on without consents.
                            grantsReadable = false;
                            log.info("[DISCOVERY] Microsoft consents not readable (DelegatedPermissionGrant.Read.All missing) — counts from assignments only");
                        } catch (Exception ignored) { /* this app without consents */ }
                    }
                }
                out.add(new DiscoveredApp("MICROSOFT", sp.path("appId").asText(), sp.path("displayName").asText("(unnamed)"),
                        host(home), users.size(), scopes, publisher, allUsers));
            }
            url = body.hasNonNull("@odata.nextLink") ? body.get("@odata.nextLink").asText() : null;
        }
        return out;
    }

    /** Every item of a Graph collection, following @odata.nextLink (at most 20 pages). */
    private List<JsonNode> pagedValues(String first, HttpEntity<Void> req) {
        List<JsonNode> out = new ArrayList<>();
        String url = first;
        int pages = 0;
        while (url != null && pages++ < 20) {
            JsonNode body = restTemplate.exchange(URI.create(url), HttpMethod.GET, req, JsonNode.class).getBody();
            if (body == null) break;
            body.path("value").forEach(out::add);
            url = body.hasNonNull("@odata.nextLink") ? body.get("@odata.nextLink").asText() : null;
        }
        return out;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() && !"null".equals(a) ? a : (b != null && !b.isBlank() && !"null".equals(b) ? b : null);
    }

    private static String host(String url) {
        if (url == null) return null;
        try {
            String h = URI.create(url.trim()).getHost();
            if (h == null) return null;
            h = h.toLowerCase(Locale.ROOT);
            return h.startsWith("www.") ? h.substring(4) : h;
        } catch (Exception e) {
            return null;
        }
    }
}
