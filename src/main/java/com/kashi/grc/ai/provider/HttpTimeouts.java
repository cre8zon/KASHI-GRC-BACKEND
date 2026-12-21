package com.kashi.grc.ai.provider;

import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Timeouts for the AI module's HTTP clients (chat model, embeddings, vector
 * store).
 *
 * AiProperties has always had connect-timeout-seconds and
 * read-timeout-seconds, but no client applied them: RestClient.builder() with
 * no request factory waits for ever. A model that stalled (Gemini under load
 * does) held the request — and the website assistant's visitor watched
 * "thinking…" until the widget gave up after 45 s with no answer, while the
 * server thread stayed stuck. With a read timeout the call fails, the
 * fallback model is tried, and the caller's own fallback answer goes out.
 *
 * The same client RestClient picks by default here (the JDK's HttpClient),
 * now with the timeouts set.
 */
public final class HttpTimeouts {

    private HttpTimeouts() {}

    public static JdkClientHttpRequestFactory factory(int connectSeconds, int readSeconds) {
        HttpClient http = HttpClient.newBuilder()
                // HTTP/1.1: a plain-http Qdrant can stumble on the h2c upgrade header.
                .version(HttpClient.Version.HTTP_1_1)
                // Honour -Dhttps.proxyHost etc. if a deployment sets them; direct otherwise.
                .proxy(ProxySelector.getDefault())
                .connectTimeout(Duration.ofSeconds(Math.max(1, connectSeconds)))
                .build();
        JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory(http);
        f.setReadTimeout(Duration.ofSeconds(Math.max(1, readSeconds)));
        return f;
    }
}