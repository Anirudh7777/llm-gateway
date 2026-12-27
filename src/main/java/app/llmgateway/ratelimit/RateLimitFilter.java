package app.llmgateway.ratelimit;

import app.llmgateway.security.ApiErrors;
import app.llmgateway.security.ApiKeyFilter;
import app.llmgateway.security.Client;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** Applies the rate limit to authenticated clients. Runs right after {@link ApiKeyFilter}. */
@Component
public class RateLimitFilter implements WebFilter, Ordered {

    private final RateLimiter limiter;

    public RateLimitFilter(RateLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        Client client = exchange.getAttribute(ApiKeyFilter.CLIENT_ATTR);
        if (client == null) {
            return chain.filter(exchange);
        }
        RateLimiter.Decision decision = limiter.tryAcquire(client);
        var headers = exchange.getResponse().getHeaders();
        headers.set("X-RateLimit-Limit", String.valueOf(decision.limit()));
        headers.set("X-RateLimit-Remaining", String.valueOf(decision.remaining()));
        if (decision.allowed()) {
            return chain.filter(exchange);
        }
        headers.set("Retry-After", String.valueOf(decision.retryAfterSeconds()));
        return ApiErrors.write(exchange, HttpStatus.TOO_MANY_REQUESTS, "rate_limited",
                "Rate limit of " + decision.limit() + " requests per minute exceeded. Retry in "
                        + decision.retryAfterSeconds() + "s.");
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
