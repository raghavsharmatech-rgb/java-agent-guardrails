package guardrails;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * DTO validation -> structured output schema.
 *
 * Describes the JSON object the model must return. {@link #validate} rejects anything that doesn't match,
 * and {@link #completeValidated} re-asks the model with the exact errors, the way a 400 response
 * tells a client what to fix.
 */
public final class OutputSchema {

    public enum Type { STRING, NUMBER, BOOLEAN, ARRAY, OBJECT }

    private record Field(Type type, boolean required, Set<String> allowed) {}

    public record Result(boolean valid, Map<String, Object> value, List<String> errors) {}

    public static final class InvalidOutputException extends RuntimeException {
        public final List<String> errors;
        public InvalidOutputException(List<String> errors) {
            super("Model output failed validation: " + String.join("; ", errors));
            this.errors = errors;
        }
    }

    private final Map<String, Field> fields = new LinkedHashMap<>();
    private boolean allowExtra = false;

    public OutputSchema required(String name, Type type) { fields.put(name, new Field(type, true, null)); return this; }
    public OutputSchema optional(String name, Type type) { fields.put(name, new Field(type, false, null)); return this; }

    /** A required string field restricted to a fixed set of values, e.g. an action or a label. */
    public OutputSchema oneOf(String name, String... values) {
        fields.put(name, new Field(Type.STRING, true, Set.of(values)));
        return this;
    }

    public OutputSchema allowExtraFields() { allowExtra = true; return this; }

    @SuppressWarnings("unchecked")
    public Result validate(String raw) {
        List<String> errors = new ArrayList<>();
        Object parsed;
        try {
            parsed = Json.parse(stripCodeFence(raw));
        } catch (Json.ParseException e) {
            return new Result(false, null, List.of("not valid JSON: " + e.getMessage()));
        }
        if (!(parsed instanceof Map<?, ?>)) {
            return new Result(false, null, List.of("expected a JSON object"));
        }
        Map<String, Object> obj = (Map<String, Object>) parsed;
        for (var e : fields.entrySet()) {
            String name = e.getKey();
            Field f = e.getValue();
            Object v = obj.get(name);
            if (v == null) {
                if (f.required()) errors.add("missing required field '" + name + "'");
                continue;
            }
            if (!matches(f.type(), v)) {
                errors.add("field '" + name + "' should be " + f.type().name().toLowerCase());
            } else if (f.allowed() != null && !f.allowed().contains(v)) {
                errors.add("field '" + name + "' must be one of " + f.allowed().stream().sorted().toList() + ", got '" + v + "'");
            }
        }
        if (!allowExtra) {
            for (String k : obj.keySet()) if (!fields.containsKey(k)) errors.add("unexpected field '" + k + "'");
        }
        return errors.isEmpty() ? new Result(true, obj, List.of()) : new Result(false, obj, errors);
    }

    /**
     * Calls the model, validates, and on failure re-asks with the validation errors appended.
     * Throws {@link InvalidOutputException} if it still doesn't match after {@code maxRepairs} extra attempts.
     */
    public Map<String, Object> completeValidated(LlmClient client, String prompt, int maxRepairs) throws Exception {
        String currentPrompt = prompt;
        List<String> lastErrors = List.of();
        for (int attempt = 0; attempt <= maxRepairs; attempt++) {
            Result r = validate(client.complete(currentPrompt));
            if (r.valid()) return r.value();
            lastErrors = r.errors();
            currentPrompt = prompt + "\n\nYour previous answer was rejected: " + String.join("; ", r.errors())
                    + ". Reply with only a JSON object that fixes these problems.";
        }
        throw new InvalidOutputException(lastErrors);
    }

    private static boolean matches(Type t, Object v) {
        return switch (t) {
            case STRING -> v instanceof String;
            case NUMBER -> v instanceof Double;
            case BOOLEAN -> v instanceof Boolean;
            case ARRAY -> v instanceof List<?>;
            case OBJECT -> v instanceof Map<?, ?>;
        };
    }

    /** Models often wrap JSON in ```json fences. Accept that, reject everything else. */
    static String stripCodeFence(String raw) {
        if (raw == null) return null;
        String t = raw.strip();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            int end = t.lastIndexOf("```");
            if (nl > 0 && end > nl) return t.substring(nl + 1, end).strip();
        }
        return t;
    }
}
