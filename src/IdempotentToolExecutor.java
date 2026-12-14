package guardrails;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Idempotent endpoints -> idempotent tool calls.
 *
 * The key is built by the harness from the run id, the step number, the tool and its arguments,
 * never by the model: after a re-plan the model can invent a new key and the tool would see a fresh request.
 * The first result is stored next to the key, so a retry gets the original answer back instead of a second write.
 */
public final class IdempotentToolExecutor {

    /** Where results are kept. Use a database table with a unique key in production. */
    public interface Store {
        Object get(String key);
        /** Stores the value only if the key is absent. Returns the value that ends up stored. */
        Object putIfAbsent(String key, Object value);
    }

    public static final class InMemoryStore implements Store {
        private final Map<String, Object> map = new ConcurrentHashMap<>();
        public Object get(String key) { return map.get(key); }
        public Object putIfAbsent(String key, Object value) {
            Object prev = map.putIfAbsent(key, value);
            return prev == null ? value : prev;
        }
        public int size() { return map.size(); }
    }

    private static final Object NULL_RESULT = new Object();

    private final Store store;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public IdempotentToolExecutor(Store store) { this.store = store; }

    /** Builds the key from things the harness controls. Argument order does not change the key. */
    public static String key(String runId, int step, String tool, Map<String, Object> args) {
        String canonical = runId + "|" + step + "|" + tool + "|" + new TreeMap<>(args);
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 16);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public record Outcome(Object result, boolean replayed) {}

    public Outcome execute(String runId, int step, Tool tool, Map<String, Object> args) throws Exception {
        if (tool.effect() == Tool.Effect.READ) {
            return new Outcome(tool.execute(args), false);
        }
        String k = key(runId, step, tool.name(), args);
        Object lock = locks.computeIfAbsent(k, x -> new Object());
        synchronized (lock) {
            Object existing = store.get(k);
            if (existing != null) return new Outcome(unwrap(existing), true);
            Object result = tool.execute(args);
            store.putIfAbsent(k, result == null ? NULL_RESULT : result);
            return new Outcome(result, false);
        }
    }

    private static Object unwrap(Object o) { return o == NULL_RESULT ? null : o; }
}
