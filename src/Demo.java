package guardrails;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs every guardrail against fake models that fail in realistic ways. No API key needed.
 *
 *   javac -d out src/*.java && java -cp out guardrails.Demo
 */
public final class Demo {

    public static void main(String[] args) throws Exception {
        Clock clock = Clock.systemUTC();

        section("1. Circuit breaker -> model fallback");
        LlmClient downPrimary = p -> { throw new LlmClient.LlmUnavailableException("503 from primary"); };
        LlmClient smallModel = p -> "{\"intent\":\"refund\",\"confidence\":0.71}";
        ModelFallback fb = new ModelFallback(downPrimary, smallModel, 2, Duration.ofSeconds(30), clock);
        for (int i = 1; i <= 3; i++) System.out.println("call " + i + " -> " + fb.complete("classify") + "  circuit=" + fb.state());

        section("2. Retry with backoff + jitter");
        AtomicInteger calls = new AtomicInteger();
        LlmClient flaky = p -> {
            if (calls.incrementAndGet() < 3) throw new LlmClient.LlmUnavailableException("timeout");
            return "ok after " + calls.get() + " attempts";
        };
        RetryPolicy retry = new RetryPolicy(4, Duration.ofMillis(50), Duration.ofMillis(400),
                e -> e instanceof LlmClient.LlmUnavailableException, d -> {
                    System.out.println("  backing off " + d.toMillis() + " ms");
                    Thread.sleep(d.toMillis());
                }, new Random(7));
        System.out.println(retry.call(() -> flaky.complete("hi")));

        section("3. Rate limiter -> token budget");
        TokenBudget budget = new TokenBudget(60);
        LlmClient chatty = budget.wrap(p -> "x".repeat(120));
        try {
            chatty.complete("Summarize the ticket");
            chatty.complete("Summarize it again");
        } catch (TokenBudget.BudgetExceededException e) {
            System.out.println("stopped: " + e.getMessage());
        }

        section("4. DTO validation -> structured output schema");
        OutputSchema schema = new OutputSchema()
                .oneOf("action", "refund", "escalate", "reply")
                .required("amount", OutputSchema.Type.NUMBER)
                .required("reason", OutputSchema.Type.STRING);
        AtomicInteger tries = new AtomicInteger();
        LlmClient sloppy = p -> tries.incrementAndGet() == 1
                ? "Sure! Here's the JSON: {action: refund}"
                : "```json\n{\"action\":\"refund\",\"amount\":42.5,\"reason\":\"item arrived damaged\"}\n```";
        System.out.println("first answer rejected: " + schema.validate("Sure! Here's the JSON: {action: refund}").errors());
        System.out.println("after repair: " + schema.completeValidated(sloppy, "Decide what to do with ticket #881", 2));

        section("5-7. Tool permissions, approval gate, idempotent tool calls, traces");
        AgentTrace trace = new AgentTrace("run-42", clock);
        AtomicInteger refundsIssued = new AtomicInteger();
        Tool lookup = Tool.of("lookup_order", Tool.Effect.READ, a -> Map.of("order", a.get("order"), "total", 42.5));
        Tool note = Tool.of("add_ticket_note", Tool.Effect.WRITE, a -> "note-" + a.get("ticket"));
        Tool refund = Tool.of("issue_refund", Tool.Effect.IRREVERSIBLE, a -> "refund-" + refundsIssued.incrementAndGet());
        ToolPermissions perms = new ToolPermissions()
                .grant("support-agent", "lookup_order", "add_ticket_note", "issue_refund")
                .grant("research-agent", "lookup_order");
        ApprovalGate gate = new ApprovalGate();
        GuardedToolRunner runner = new GuardedToolRunner(perms, gate,
                new IdempotentToolExecutor(new IdempotentToolExecutor.InMemoryStore()), trace, lookup, note, refund);

        System.out.println(runner.call("research-agent", 1, "issue_refund", Map.of("order", "A-881", "amount", 42.5), "customer asked"));
        System.out.println(runner.call("support-agent", 2, "lookup_order", Map.of("order", "A-881"), "check total"));
        System.out.println(runner.call("support-agent", 3, "add_ticket_note", Map.of("ticket", "881"), "log decision"));
        System.out.println(runner.call("support-agent", 3, "add_ticket_note", Map.of("ticket", "881"), "retry after timeout"));
        GuardedToolRunner.Result held = runner.call("support-agent", 4, "issue_refund",
                Map.of("order", "A-881", "amount", 42.5), "Photo shows damaged item; order total matches refund amount");
        System.out.println(held);
        System.out.println("reviewer sees: " + gate.pending().get(0));
        String id = ((GuardedToolRunner.Held) held).approvalId();
        gate.approve(id, "raghav");
        System.out.println(runner.resume(id));
        System.out.println(runner.resume(id) + "   <- agent retried, no second refund");
        System.out.println("refunds actually issued: " + refundsIssued.get());

        System.out.println("\ntrace:");
        trace.events().forEach(e -> System.out.println("  " + e));

        section("8. Feature flags -> prompt versions you can roll back");
        PromptRegistry prompts = new PromptRegistry();
        prompts.publish("classify", "Classify this ticket: {{ticket}}");
        prompts.publish("classify", "Classify this ticket. Be creative! {{ticket}}");
        System.out.println("v" + prompts.activeVersion("classify") + ": " + prompts.render("classify", Map.of("ticket", "where is my order?")));
        System.out.println("eval pass rate dropped, rolling back to v" + prompts.rollback("classify"));

        section("9. Unit tests -> evals");
        // A deliberately naive classifier: the eval shows exactly where it breaks.
        LlmClient classifier = p -> {
            String q = p.toLowerCase();
            return q.contains("refund") || q.contains("broken") ? "refund" : q.contains("where") ? "shipping" : "other";
        };
        EvalSuite evals = new EvalSuite()
                .add("refund-1", "I want a refund", "refund", "refund"::equals)
                .add("refund-2", "It arrived broken", "refund", "refund"::equals)
                .add("ship-1", "Where is my parcel?", "shipping", "shipping"::equals)
                .add("ship-2", "Has my order left the warehouse?", "shipping", "shipping"::equals);
        System.out.print(evals.run(classifier).summary());

        section("10. Thread pool limits -> max parallel LLM calls");
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(2, Duration.ofMillis(100));
        System.out.println("slots free: " + limiter.available());
    }

    private static void section(String title) {
        System.out.println("\n=== " + title + " ===");
    }
}
