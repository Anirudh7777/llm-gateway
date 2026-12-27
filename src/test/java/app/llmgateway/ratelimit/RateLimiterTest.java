package app.llmgateway.ratelimit;

import app.llmgateway.security.Client;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Time is faked, so these tests run instantly and never flake. */
class RateLimiterTest {

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final RateLimiter limiter = new RateLimiter(nanos::get);

    private void advanceSeconds(long s) {
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(s));
    }

    @Test
    void allowsABurstUpToTheLimitThenRejects() {
        Client c = new Client("c", 3);

        assertThat(limiter.tryAcquire(c).allowed()).isTrue();
        assertThat(limiter.tryAcquire(c).allowed()).isTrue();
        RateLimiter.Decision third = limiter.tryAcquire(c);
        assertThat(third.allowed()).isTrue();
        assertThat(third.remaining()).isZero();

        RateLimiter.Decision fourth = limiter.tryAcquire(c);
        assertThat(fourth.allowed()).isFalse();
        assertThat(fourth.limit()).isEqualTo(3);
        assertThat(fourth.retryAfterSeconds()).isPositive();
    }

    @Test
    void tokensRefillContinuouslyNotInOneBigReset() {
        Client c = new Client("c", 2); // 2 per minute = one token every 30s
        limiter.tryAcquire(c);
        limiter.tryAcquire(c);
        assertThat(limiter.tryAcquire(c).allowed()).isFalse();

        advanceSeconds(15); // half a token: still not enough
        assertThat(limiter.tryAcquire(c).allowed()).isFalse();

        advanceSeconds(15); // now a full token has accumulated
        assertThat(limiter.tryAcquire(c).allowed()).isTrue();
        assertThat(limiter.tryAcquire(c).allowed()).isFalse();
    }

    @Test
    void retryAfterTellsTheCallerHowLongToWait() {
        Client c = new Client("c", 2);
        limiter.tryAcquire(c);
        limiter.tryAcquire(c);

        RateLimiter.Decision denied = limiter.tryAcquire(c);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isBetween(29L, 31L);

        advanceSeconds(denied.retryAfterSeconds());
        assertThat(limiter.tryAcquire(c).allowed()).isTrue();
    }

    @Test
    void bucketNeverHoldsMoreThanItsCapacity() {
        Client c = new Client("c", 2);
        advanceSeconds(3600); // an idle hour must not bank 120 requests

        assertThat(limiter.tryAcquire(c).allowed()).isTrue();
        assertThat(limiter.tryAcquire(c).allowed()).isTrue();
        assertThat(limiter.tryAcquire(c).allowed()).isFalse();
    }

    @Test
    void clientsHaveIndependentBuckets() {
        Client a = new Client("a", 1);
        Client b = new Client("b", 1);

        assertThat(limiter.tryAcquire(a).allowed()).isTrue();
        assertThat(limiter.tryAcquire(a).allowed()).isFalse();
        assertThat(limiter.tryAcquire(b).allowed()).isTrue();
    }
}
