package guardrails;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Role-based access -> tool permissions scoped per agent.
 *
 * An agent can only call the tools it was granted. A research agent can read the ledger but never post to it.
 * Deny by default: an agent with no grants can call nothing.
 */
public final class ToolPermissions {

    public static final class PermissionDeniedException extends RuntimeException {
        public PermissionDeniedException(String message) { super(message); }
    }

    private final Map<String, Set<String>> grants = new HashMap<>();

    public ToolPermissions grant(String agent, String... tools) {
        grants.computeIfAbsent(agent, a -> new HashSet<>()).addAll(Set.of(tools));
        return this;
    }

    public boolean allowed(String agent, String tool) {
        return grants.getOrDefault(agent, Set.of()).contains(tool);
    }

    public void check(String agent, String tool) {
        if (!allowed(agent, tool)) {
            throw new PermissionDeniedException("Agent '" + agent + "' is not allowed to call '" + tool + "'");
        }
    }
}
