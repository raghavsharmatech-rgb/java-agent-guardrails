package guardrails;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * MDC / distributed tracing -> agent traces.
 *
 * Every prompt, tool call, result and guardrail decision for one run, in order.
 * When an agent gives a weird answer, this is how you find out which step went wrong.
 */
public final class AgentTrace {

    public enum Kind { PROMPT, MODEL_OUTPUT, TOOL_CALL, TOOL_RESULT, REPLAYED, BLOCKED, HELD_FOR_APPROVAL, ERROR }

    public record Event(Instant at, String runId, int step, Kind kind, String detail) {
        @Override public String toString() {
            return String.format("%s run=%s step=%d %-17s %s", at, runId, step, kind, detail);
        }
    }

    private final String runId;
    private final Clock clock;
    private final List<Event> events = new ArrayList<>();

    public AgentTrace(String runId, Clock clock) {
        this.runId = runId;
        this.clock = clock;
    }

    public synchronized void record(int step, Kind kind, String detail) {
        events.add(new Event(clock.instant(), runId, step, kind, truncate(detail, 300)));
    }

    public synchronized List<Event> events() { return List.copyOf(events); }

    public synchronized long count(Kind kind) { return events.stream().filter(e -> e.kind() == kind).count(); }

    public String runId() { return runId; }

    private static String truncate(String s, int max) {
        if (s == null) return "null";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
