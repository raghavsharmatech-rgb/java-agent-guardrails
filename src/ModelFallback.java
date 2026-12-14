package guardrails;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Circuit breaker -> model fallback.
 *
 * Calls the primary model until it fails {@code failureThreshold} times in a row,
 * then opens the circuit and routes every call to the fallback model for {@code cooldown}.
 * After the cooldown one trial call goes to the primary again (half-open).
 */
public final class ModelFallback implements LlmClient {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final LlmClient primary;
    private final LlmClient fallback;
    private final int failureThreshold;
    private final Duration cooldown;
    private final Clock clock;

    private State state = State.CLOSED;
    private int consecutiveFailures = 0;
    private Instant openedAt = Instant.MIN;

    public ModelFallback(LlmClient primary, LlmClient fallback, int failureThreshold, Duration cooldown, Clock clock) {
        if (failureThreshold < 1) throw new IllegalArgumentException("failureThreshold must be >= 1");
        this.primary = primary;
        this.fallback = fallback;
        this.failureThreshold = failureThreshold;
        this.cooldown = cooldown;
        this.clock = clock;
    }

    @Override
    public synchronized String complete(String prompt) throws Exception {
        if (state == State.OPEN) {
            if (clock.instant().isBefore(openedAt.plus(cooldown))) {
                return fallback.complete(prompt);
            }
            state = State.HALF_OPEN;
        }
        try {
            String out = primary.complete(prompt);
            consecutiveFailures = 0;
            state = State.CLOSED;
            return out;
        } catch (Exception e) {
            consecutiveFailures++;
            if (state == State.HALF_OPEN || consecutiveFailures >= failureThreshold) {
                state = State.OPEN;
                openedAt = clock.instant();
            }
            return fallback.complete(prompt);
        }
    }

    public synchronized State state() { return state; }
}
