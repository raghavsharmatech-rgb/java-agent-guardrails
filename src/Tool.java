package guardrails;

import java.util.Map;

/** A function the agent can call. Marks whether it only reads, writes, or does something that can't be undone. */
public interface Tool {

    enum Effect {
        /** Safe to call any number of times. */
        READ,
        /** Changes state; must be idempotent on retry. */
        WRITE,
        /** Can't be undone (payment, delete, email to a customer); needs a person to approve. */
        IRREVERSIBLE
    }

    String name();

    Effect effect();

    Object execute(Map<String, Object> args) throws Exception;

    static Tool of(String name, Effect effect, ToolFunction fn) {
        return new Tool() {
            public String name() { return name; }
            public Effect effect() { return effect; }
            public Object execute(Map<String, Object> args) throws Exception { return fn.apply(args); }
        };
    }

    @FunctionalInterface
    interface ToolFunction { Object apply(Map<String, Object> args) throws Exception; }
}
