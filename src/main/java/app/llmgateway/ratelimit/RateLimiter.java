package app.llmgateway.ratelimit;

import app.llmgateway.security.Client;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Per-client token-bucket rate limiter.
 *
 * <p>Each client gets a bucket holding up to {@code requestsPerMinute} tokens.
 * A request spends one token; tokens refill continuously at
 * {@code requestsPerMinute / 60} per second. So a client can burst up to its
 * limit and then settles to the steady rate, with no "everything resets at
 * :00" cliff like a fixed window has.
 */
@Component
public class RateLimiter {

    /** The outcome of one attempt, with what the response headers need. */
    public record Decision(boolean allowed, int limit, int remaining, long retryAfterSeconds) {
    }

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final LongSupplier nanoClock;

    @Autowired
    public RateLimiter() {
        this(System::nanoTime);
    }

    /** Test seam: lets tests move time without sleeping. */
    RateLimiter(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    public Decision tryAcquire(Client client) {
        long now = nanoClock.getAsLong();
        Bucket bucket = buckets.computeIfAbsent(client.name(),
                name -> new Bucket(client.requestsPerMinute(), now));
        return bucket.tryConsume(now);
    }

    private static final class Bucket {
        private final int capacity;
        private final double refillPerNano;
        private double tokens;
        private long lastNanos;

        Bucket(int capacity, long now) {
            this.capacity = capacity;
            this.refillPerNano = capacity / 60_000_000_000.0;
            this.tokens = capacity;
            this.lastNanos = now;
        }

        synchronized Decision tryConsume(long now) {
            long elapsed = Math.max(0, now - lastNanos);
            tokens = Math.min(capacity, tokens + elapsed * refillPerNano);
            lastNanos = now;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return new Decision(true, capacity, (int) Math.floor(tokens), 0);
            }
            double missing = 1.0 - tokens;
            long waitSeconds = (long) Math.ceil(missing / refillPerNano / 1_000_000_000.0);
            return new Decision(false, capacity, 0, Math.max(1, waitSeconds));
        }
    }
}
