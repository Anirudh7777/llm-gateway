package app.llmgateway.security;

import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Authenticates every /v1/** request by its X-API-Key header and stores the
 * resulting {@link Client} on the exchange for the filters and handlers after it.
 * Actuator endpoints are not under /v1 and are left open.
 */
@Component
public class ApiKeyFilter implements WebFilter, Ordered {

    public static final String CLIENT_ATTR = "gateway.client";
    public static final String HEADER = "X-API-Key";

    private final ClientRegistry registry;

    public ApiKeyFilter(ClientRegistry registry) {
        this.registry = registry;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!exchange.getRequest().getPath().value().startsWith("/v1/")) {
            return chain.filter(exchange);
        }
        String key = exchange.getRequest().getHeaders().getFirst(HEADER);
        return registry.authenticate(key)
                .map(client -> {
                    exchange.getAttributes().put(CLIENT_ATTR, client);
                    return chain.filter(exchange);
                })
                .orElseGet(() -> ApiErrors.write(exchange, HttpStatus.UNAUTHORIZED,
                        "unauthorized", "Missing or invalid " + HEADER + " header"));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}
