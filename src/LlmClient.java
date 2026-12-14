package guardrails;

/**
 * The one component in the system that can make things up.
 * Everything else in this library exists to wrap it safely.
 */
@FunctionalInterface
public interface LlmClient {

    /** Sends a prompt and returns the raw model output. May throw, time out, or return garbage. */
    String complete(String prompt) throws Exception;

    /** Thrown by a client when the provider is down, rate limited or too slow. */
    class LlmUnavailableException extends RuntimeException {
        public LlmUnavailableException(String message) { super(message); }
    }
}
