package guardrails;

import java.util.HashMap;
import java.util.Map;

/**
 * One guarded path for every tool call: permission check, approval gate for irreversible actions,
 * idempotency for writes, and a trace entry for each decision.
 *
 * Let the agent plan freely; make the step that changes something go through here.
 */
public final class GuardedToolRunner {

    public sealed interface Result permits Executed, Held, Blocked {}
    public record Executed(Object value, boolean replayed) implements Result {}
    public record Held(String approvalId, String reason) implements Result {}
    public record Blocked(String reason) implements Result {}

    private final Map<String, Tool> tools = new HashMap<>();
    private final ToolPermissions permissions;
    private final ApprovalGate gate;
    private final IdempotentToolExecutor executor;
    private final AgentTrace trace;
    private final Map<String, Integer> stepOfApproval = new HashMap<>();

    public GuardedToolRunner(ToolPermissions permissions, ApprovalGate gate,
                             IdempotentToolExecutor executor, AgentTrace trace, Tool... tools) {
        this.permissions = permissions;
        this.gate = gate;
        this.executor = executor;
        this.trace = trace;
        for (Tool t : tools) this.tools.put(t.name(), t);
    }

    /**
     * @param reason why the agent wants to do this; shown to the reviewer if the call is held
     */
    public Result call(String agent, int step, String toolName, Map<String, Object> args, String reason) {
        trace.record(step, AgentTrace.Kind.TOOL_CALL, agent + " -> " + toolName + args);
        Tool tool = tools.get(toolName);
        if (tool == null) {
            trace.record(step, AgentTrace.Kind.BLOCKED, "unknown tool " + toolName);
            return new Blocked("Unknown tool '" + toolName + "'");
        }
        if (!permissions.allowed(agent, toolName)) {
            String msg = "Agent '" + agent + "' is not allowed to call '" + toolName + "'";
            trace.record(step, AgentTrace.Kind.BLOCKED, msg);
            return new Blocked(msg);
        }
        if (tool.effect() == Tool.Effect.IRREVERSIBLE) {
            ApprovalGate.Request r = gate.submit(agent, toolName, args, reason);
            synchronized (stepOfApproval) { stepOfApproval.put(r.id, step); }
            trace.record(step, AgentTrace.Kind.HELD_FOR_APPROVAL, r.id + ": " + reason);
            return new Held(r.id, reason);
        }
        return run(agent, step, tool, args);
    }

    /** Runs a call that a person approved. Rejected or still-pending requests are not run. */
    public Result resume(String approvalId) {
        ApprovalGate.Request r = gate.get(approvalId);
        if (r == null) return new Blocked("Unknown approval " + approvalId);
        int step;
        synchronized (stepOfApproval) { step = stepOfApproval.getOrDefault(approvalId, -1); }
        if (r.status() != ApprovalGate.Status.APPROVED) {
            trace.record(step, AgentTrace.Kind.BLOCKED, approvalId + " is " + r.status());
            return new Blocked(approvalId + " is " + r.status());
        }
        return run(r.agent, step, tools.get(r.tool), r.args);
    }

    private Result run(String agent, int step, Tool tool, Map<String, Object> args) {
        try {
            IdempotentToolExecutor.Outcome o = executor.execute(trace.runId(), step, tool, args);
            trace.record(step, o.replayed() ? AgentTrace.Kind.REPLAYED : AgentTrace.Kind.TOOL_RESULT,
                    tool.name() + " => " + o.result());
            return new Executed(o.result(), o.replayed());
        } catch (Exception e) {
            trace.record(step, AgentTrace.Kind.ERROR, tool.name() + " failed: " + e.getMessage());
            return new Blocked(tool.name() + " failed: " + e.getMessage());
        }
    }
}
