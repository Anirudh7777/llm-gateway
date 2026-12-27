package app.llmgateway.api;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the whole gateway (filters, handlers, WebClient) against a fake
 * upstream. MockWebServer plays the part of the inference server, so these
 * tests need no model and no Python, and CI can run them anywhere.
 *
 * <p>Each test that looks at usage totals uses its own API key, so tests can
 * run in any order without disturbing each other's counts.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureWebTestClient
class GatewayIntegrationTest {

    static final MockWebServer UPSTREAM = new MockWebServer();

    static {
        try {
            UPSTREAM.start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("gateway.upstream-url", () -> "http://localhost:" + UPSTREAM.getPort());
        r.add("gateway.request-timeout", () -> "PT1S");
        r.add("gateway.max-tokens-limit", () -> "100");

        r.add("gateway.keys[0].name", () -> "main");
        r.add("gateway.keys[0].key", () -> "main-key");
        r.add("gateway.keys[0].requests-per-minute", () -> "1000");

        r.add("gateway.keys[1].name", () -> "limited");
        r.add("gateway.keys[1].key", () -> "limited-key");
        r.add("gateway.keys[1].requests-per-minute", () -> "2");

        r.add("gateway.keys[2].name", () -> "usage");
        r.add("gateway.keys[2].key", () -> "usage-key");
        r.add("gateway.keys[2].requests-per-minute", () -> "1000");

        r.add("gateway.keys[3].name", () -> "streamer");
        r.add("gateway.keys[3].key", () -> "stream-key");
        r.add("gateway.keys[3].requests-per-minute", () -> "1000");
    }

    @AfterAll
    static void stopUpstream() throws IOException {
        UPSTREAM.shutdown();
    }

    @Autowired
    WebTestClient client;

    /**
     * MockWebServer remembers every request it has ever received. Clear that
     * record first, so a test inspecting "the request the gateway forwarded"
     * sees its own request and not one left over from an earlier test.
     */
    @BeforeEach
    void forgetEarlierRequests() throws InterruptedException {
        while (UPSTREAM.takeRequest(10, TimeUnit.MILLISECONDS) != null) {
            // drain
        }
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
    }

    private WebTestClient.ResponseSpec post(String key, String body) {
        return client.post().uri("/v1/completions")
                .header("X-API-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange();
    }

    // ---- authentication ----------------------------------------------------

    @Test
    @DisplayName("a request with no API key is rejected with 401")
    void missingKeyIs401() {
        client.post().uri("/v1/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"prompt\":\"hi\"}")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("unauthorized");
    }

    @Test
    @DisplayName("a request with a wrong API key is rejected with 401")
    void wrongKeyIs401() {
        post("not-a-real-key", "{\"prompt\":\"hi\"}")
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("the health endpoint stays open without a key")
    void healthIsOpen() {
        client.get().uri("/actuator/health").exchange().expectStatus().isOk();
    }

    // ---- the normal path ---------------------------------------------------

    @Test
    @DisplayName("a completion is forwarded, answered, and its tokens are counted")
    void completionIsForwardedAndCounted() throws Exception {
        UPSTREAM.enqueue(json("{\"object\":\"text_completion\","
                + "\"choices\":[{\"index\":0,\"text\":\"hello\",\"finish_reason\":\"length\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5}}"));

        post("usage-key", "{\"prompt\":\"say hi\"}")
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.choices[0].text").isEqualTo("hello")
                .jsonPath("$.usage.completion_tokens").isEqualTo(5);

        // The gateway filled in the defaults before forwarding.
        RecordedRequest forwarded = UPSTREAM.takeRequest(2, TimeUnit.SECONDS);
        assertThat(forwarded).isNotNull();
        assertThat(forwarded.getPath()).isEqualTo("/v1/completions");
        String sent = forwarded.getBody().readUtf8();
        assertThat(sent).contains("\"prompt\":\"say hi\"")
                .contains("\"max_tokens\":64")
                .contains("\"stream\":false");

        client.get().uri("/v1/usage").header("X-API-Key", "usage-key")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.client").isEqualTo("usage")
                .jsonPath("$.requests").isEqualTo(1)
                .jsonPath("$.errors").isEqualTo(0)
                .jsonPath("$.promptTokens").isEqualTo(3)
                .jsonPath("$.completionTokens").isEqualTo(5);
    }

    @Test
    @DisplayName("a streamed completion is relayed event by event and tokens are counted")
    void streamIsRelayedAndCounted() {
        String sse = "data: {\"choices\":[{\"index\":0,\"text\":\"Hel\",\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"text\":\"lo\",\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"text\":\"\",\"finish_reason\":\"length\"}]}\n\n"
                + "data: [DONE]\n\n";
        UPSTREAM.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse));

        List<ServerSentEvent<String>> events = client.post().uri("/v1/completions")
                .header("X-API-Key", "stream-key")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"prompt\":\"hi\",\"stream\":true}")
                .exchange()
                .expectStatus().isOk()
                .returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() {
                })
                .getResponseBody()
                .collectList()
                .block(Duration.ofSeconds(5));

        assertThat(events).hasSize(4);
        assertThat(events.get(0).data()).contains("Hel");
        assertThat(events.get(3).data()).isEqualTo("[DONE]");

        // Usage is recorded when the stream finishes, which can be a moment
        // after the caller has read the last event, so poll briefly.
        long completionTokens = -1;
        for (int i = 0; i < 20 && completionTokens != 2; i++) {
            byte[] body = client.get().uri("/v1/usage").header("X-API-Key", "stream-key")
                    .exchange().expectStatus().isOk()
                    .expectBody().returnResult().getResponseBody();
            String text = new String(body);
            completionTokens = text.contains("\"completionTokens\":2") ? 2 : -1;
            if (completionTokens != 2) {
                sleep(100);
            }
        }
        assertThat(completionTokens)
                .as("two token events (not the final event, not [DONE]) should be counted")
                .isEqualTo(2);
    }

    // ---- validation ----------------------------------------------------------

    @Test
    @DisplayName("bad requests are rejected before they reach the model")
    void invalidRequestsAre400() {
        int before = UPSTREAM.getRequestCount();

        post("main-key", "{\"prompt\":\"\"}")
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error.code").isEqualTo("invalid_request");

        post("main-key", "{\"prompt\":\"hi\",\"max_tokens\":101}")
                .expectStatus().isBadRequest();

        post("main-key", "{\"prompt\":\"hi\",\"max_tokens\":0}")
                .expectStatus().isBadRequest();

        post("main-key", "{\"prompt\":\"hi\",\"temperature\":5}")
                .expectStatus().isBadRequest();

        post("main-key", "{this is not json")
                .expectStatus().isBadRequest();

        assertThat(UPSTREAM.getRequestCount())
                .as("none of these should have been forwarded")
                .isEqualTo(before);
    }

    // ---- upstream failures -----------------------------------------------------

    @Test
    @DisplayName("an upstream 500 becomes a 502")
    void upstreamErrorIs502() {
        UPSTREAM.enqueue(new MockResponse().setResponseCode(500));

        post("main-key", "{\"prompt\":\"hi\"}")
                .expectStatus().isEqualTo(502)
                .expectBody().jsonPath("$.error.code").isEqualTo("upstream_error");
    }

    @Test
    @DisplayName("a slow upstream becomes a 504 instead of hanging")
    void slowUpstreamIs504() {
        UPSTREAM.enqueue(json("{}").setHeadersDelay(3, TimeUnit.SECONDS));

        post("main-key", "{\"prompt\":\"hi\"}")
                .expectStatus().isEqualTo(504)
                .expectBody().jsonPath("$.error.code").isEqualTo("upstream_timeout");
    }

    // ---- rate limiting ---------------------------------------------------------

    @Test
    @DisplayName("the third request in a minute is rejected with 429 and Retry-After")
    void rateLimitReturns429() {
        UPSTREAM.enqueue(json("{\"choices\":[{\"text\":\"a\",\"finish_reason\":\"length\"}],"
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}"));
        UPSTREAM.enqueue(json("{\"choices\":[{\"text\":\"b\",\"finish_reason\":\"length\"}],"
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}"));

        post("limited-key", "{\"prompt\":\"one\"}")
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-RateLimit-Limit", "2")
                .expectHeader().valueEquals("X-RateLimit-Remaining", "1");
        post("limited-key", "{\"prompt\":\"two\"}")
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-RateLimit-Remaining", "0");

        post("limited-key", "{\"prompt\":\"three\"}")
                .expectStatus().isEqualTo(429)
                .expectHeader().exists("Retry-After")
                .expectBody().jsonPath("$.error.code").isEqualTo("rate_limited");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
