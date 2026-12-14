package guardrails;

/**
 * Rate limiter -> token budget per request.
 *
 * One agent run gets a fixed number of tokens. Each model call is charged before it is sent,
 * so a runaway loop stops at the budget instead of at the end of the month's invoice.
 */
public final class TokenBudget {

    public static final class BudgetExceededException extends RuntimeException {
        public BudgetExceededException(String message) { super(message); }
    }

    private final int limit;
    private int used = 0;

    public TokenBudget(int limit) {
        if (limit <= 0) throw new IllegalArgumentException("limit must be > 0");
        this.limit = limit;
    }

    /** Rough estimate used when the provider's tokenizer isn't available: ~4 characters per token. */
    public static int estimateTokens(String text) {
        return text == null || text.isEmpty() ? 0 : Math.max(1, (text.length() + 3) / 4);
    }

    /** Reserves tokens for a call, or throws without reserving anything if it would go over. */
    public synchronized void charge(int tokens) {
        if (tokens < 0) throw new IllegalArgumentException("tokens must be >= 0");
        if (used + tokens > limit) {
            throw new BudgetExceededException("Token budget exceeded: used " + used + " + " + tokens + " > " + limit);
        }
        used += tokens;
    }

    /** Wraps a client so every prompt and response is charged against this budget. */
    public LlmClient wrap(LlmClient client) {
        return prompt -> {
            charge(estimateTokens(prompt));
            String out = client.complete(prompt);
            charge(estimateTokens(out));
            return out;
        };
    }

    public synchronized int used() { return used; }
    public synchronized int remaining() { return limit - used; }
}
