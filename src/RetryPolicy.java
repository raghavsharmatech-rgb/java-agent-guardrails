package guardrails;

import java.time.Duration;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.function.Predicate;

/**
 * Retries with exponential backoff and full jitter, the same way you'd call any flaky downstream service.
 *
 * Only retry what is safe to retry: pair this with {@link IdempotentToolExecutor} for anything that writes.
 */
public final class RetryPolicy {

    /** Lets tests run without real sleeps. */
    @FunctionalInterface
    public interface Sleeper { void sleep(Duration d) throws InterruptedException; }

    private final int maxAttempts;
    private final Duration baseDelay;
    private final Duration maxDelay;
    private final Predicate<Exception> retryable;
    private final Sleeper sleeper;
    private final Random random;

    public RetryPolicy(int maxAttempts, Duration baseDelay, Duration maxDelay,
                       Predicate<Exception> retryable, Sleeper sleeper, Random random) {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be >= 1");
        this.maxAttempts = maxAttempts;
        this.baseDelay = baseDelay;
        this.maxDelay = maxDelay;
        this.retryable = retryable;
        this.sleeper = sleeper;
        this.random = random;
    }

    public static RetryPolicy defaults() {
        return new RetryPolicy(3, Duration.ofMillis(200), Duration.ofSeconds(5),
                e -> e instanceof LlmClient.LlmUnavailableException,
                d -> Thread.sleep(d.toMillis()), new Random());
    }

    public <T> T call(Callable<T> action) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return action.call();
            } catch (Exception e) {
                last = e;
                if (attempt == maxAttempts || !retryable.test(e)) throw e;
                sleeper.sleep(delayFor(attempt));
            }
        }
        throw last; // unreachable
    }

    /** Full jitter: random value between 0 and min(maxDelay, base * 2^(attempt-1)). */
    Duration delayFor(int attempt) {
        long cap = Math.min(maxDelay.toMillis(), baseDelay.toMillis() * (1L << Math.min(attempt - 1, 20)));
        return Duration.ofMillis((long) (random.nextDouble() * cap));
    }
}
