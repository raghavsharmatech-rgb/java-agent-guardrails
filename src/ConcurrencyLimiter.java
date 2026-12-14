package guardrails;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Thread pool limits -> max parallel LLM calls.
 *
 * A fan-out agent can fire dozens of calls at once and hit the provider's rate limit for everyone.
 * This caps calls in flight and fails fast if a slot doesn't free up in time.
 */
public final class ConcurrencyLimiter {

    private final Semaphore permits;
    private final Duration acquireTimeout;

    public ConcurrencyLimiter(int maxInFlight, Duration acquireTimeout) {
        if (maxInFlight < 1) throw new IllegalArgumentException("maxInFlight must be >= 1");
        this.permits = new Semaphore(maxInFlight, true);
        this.acquireTimeout = acquireTimeout;
    }

    public LlmClient wrap(LlmClient client) {
        return prompt -> {
            if (!permits.tryAcquire(acquireTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new LlmClient.LlmUnavailableException("No free LLM slot within " + acquireTimeout.toMillis() + " ms");
            }
            try {
                return client.complete(prompt);
            } finally {
                permits.release();
            }
        };
    }

    public int available() { return permits.availablePermits(); }
}
