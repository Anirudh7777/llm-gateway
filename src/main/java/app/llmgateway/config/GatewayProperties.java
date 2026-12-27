package app.llmgateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * Everything configurable about the gateway, bound from the {@code gateway.*}
 * properties (see application.yml).
 */
@ConfigurationProperties("gateway")
public record GatewayProperties(
        String upstreamUrl,
        Duration requestTimeout,
        int maxTokensLimit,
        List<ClientKey> keys) {

    /** One API key and the rate limit that goes with it. */
    public record ClientKey(String name, String key, int requestsPerMinute) {
        public ClientKey {
            if (requestsPerMinute <= 0) {
                requestsPerMinute = 60;
            }
        }
    }

    public GatewayProperties {
        if (upstreamUrl == null || upstreamUrl.isBlank()) {
            upstreamUrl = "http://localhost:8000";
        }
        if (requestTimeout == null) {
            requestTimeout = Duration.ofSeconds(60);
        }
        if (maxTokensLimit <= 0) {
            maxTokensLimit = 256;
        }
        keys = keys == null ? List.of() : List.copyOf(keys);
    }
}
