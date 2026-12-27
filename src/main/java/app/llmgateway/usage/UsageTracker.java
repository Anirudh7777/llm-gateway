package app.llmgateway.usage;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts requests and tokens per client. Exposed two ways: GET /v1/usage for a
 * client to see its own totals, and Micrometer counters (gateway.requests,
 * gateway.tokens) for Prometheus.
 *
 * <p>Totals are in memory and reset on restart. That is a deliberate scope
 * limit, not an oversight: durable billing-grade usage would go in a database.
 */
@Component
public class UsageTracker {

    public record Snapshot(String client, long requests, long errors,
                           long promptTokens, long completionTokens) {
    }

    private static final class Totals {
        final AtomicLong requests = new AtomicLong();
        final AtomicLong errors = new AtomicLong();
        final AtomicLong promptTokens = new AtomicLong();
        final AtomicLong completionTokens = new AtomicLong();
    }

    private final ConcurrentHashMap<String, Totals> totals = new ConcurrentHashMap<>();
    private final MeterRegistry registry;

    public UsageTracker(MeterRegistry registry) {
        this.registry = registry;
    }

    public void record(String client, boolean success, long promptTokens, long completionTokens) {
        Totals t = totals.computeIfAbsent(client, c -> new Totals());
        t.requests.incrementAndGet();
        if (!success) {
            t.errors.incrementAndGet();
        }
        t.promptTokens.addAndGet(promptTokens);
        t.completionTokens.addAndGet(completionTokens);

        registry.counter("gateway.requests", "client", client,
                "outcome", success ? "ok" : "error").increment();
        registry.counter("gateway.tokens", "client", client, "type", "prompt")
                .increment(promptTokens);
        registry.counter("gateway.tokens", "client", client, "type", "completion")
                .increment(completionTokens);
    }

    public Snapshot snapshot(String client) {
        Totals t = totals.get(client);
        if (t == null) {
            return new Snapshot(client, 0, 0, 0, 0);
        }
        return new Snapshot(client, t.requests.get(), t.errors.get(),
                t.promptTokens.get(), t.completionTokens.get());
    }
}
