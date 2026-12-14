package guardrails;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Plain-Java tests with a tiny runner, so the project builds with nothing but a JDK.
 *
 *   javac -d out src/*.java test/*.java && java -cp out guardrails.GuardrailsTest
 */
public final class GuardrailsTest {

    private static int passed = 0;
    private static final List<String> failed = new ArrayList<>();

    public static void main(String[] args) {
        test("fallback opens after threshold and serves fallback", GuardrailsTest::fallbackOpens);
        test("fallback half-opens after cooldown and closes on success", GuardrailsTest::fallbackRecovers);
        test("retry succeeds after transient failures", GuardrailsTest::retrySucceeds);
        test("retry does not retry non-retryable errors", GuardrailsTest::retrySkipsNonRetryable);
        test("retry delay stays within the exponential cap", GuardrailsTest::retryDelayCapped);
        test("token budget blocks the call that would exceed it", GuardrailsTest::budgetBlocks);
        test("json parser handles nested values and escapes", GuardrailsTest::jsonParses);
        test("json parser rejects trailing garbage", GuardrailsTest::jsonRejectsGarbage);
        test("schema reports missing, wrong-type and extra fields", GuardrailsTest::schemaErrors);
        test("schema accepts fenced JSON and enforces oneOf", GuardrailsTest::schemaFenceAndEnum);
        test("schema repair loop feeds errors back to the model", GuardrailsTest::schemaRepair);
        test("schema gives up after max repairs", GuardrailsTest::schemaGivesUp);
        test("idempotency key ignores argument order", GuardrailsTest::keyStable);
        test("retried write returns stored result without re-executing", GuardrailsTest::idempotentReplay);
        test("concurrent duplicate writes execute once", GuardrailsTest::idempotentConcurrent);
        test("permissions deny by default", GuardrailsTest::permissionsDeny);
        test("irreversible tool is held until approved", GuardrailsTest::approvalHolds);
        test("rejected approval never executes", GuardrailsTest::approvalRejected);
        test("approval request needs a reason", GuardrailsTest::approvalNeedsReason);
        test("trace records every decision in order", GuardrailsTest::traceRecords);
        test("prompt registry rolls back and catches unfilled placeholders", GuardrailsTest::promptRollback);
        test("eval suite computes pass rate and fails below threshold", GuardrailsTest::evalPassRate);
        test("concurrency limiter caps calls in flight", GuardrailsTest::limiterCaps);

        System.out.printf("%n%d passed, %d failed%n", passed, failed.size());
        failed.forEach(f -> System.out.println("  FAILED: " + f));
        if (!failed.isEmpty()) System.exit(1);
    }

    // ---- fallback ----

    static void fallbackOpens() throws Exception {
        MutableClock clock = new MutableClock();
        AtomicInteger primaryCalls = new AtomicInteger();
        LlmClient primary = p -> { primaryCalls.incrementAndGet(); throw new LlmClient.LlmUnavailableException("down"); };
        ModelFallback fb = new ModelFallback(primary, p -> "fallback", 2, Duration.ofSeconds(10), clock);
        eq("fallback", fb.complete("a"));
        eq(ModelFallback.State.CLOSED, fb.state());
        eq("fallback", fb.complete("b"));
        eq(ModelFallback.State.OPEN, fb.state());
        fb.complete("c");
        eq(2, primaryCalls.get()); // open circuit skips the primary
    }

    static void fallbackRecovers() throws Exception {
        MutableClock clock = new MutableClock();
        AtomicInteger n = new AtomicInteger();
        LlmClient primary = p -> {
            if (n.incrementAndGet() == 1) throw new LlmClient.LlmUnavailableException("down");
            return "primary";
        };
        ModelFallback fb = new ModelFallback(primary, p -> "fallback", 1, Duration.ofSeconds(10), clock);
        eq("fallback", fb.complete("a"));
        eq(ModelFallback.State.OPEN, fb.state());
        clock.advance(Duration.ofSeconds(11));
        eq("primary", fb.complete("b"));
        eq(ModelFallback.State.CLOSED, fb.state());
    }

    // ---- retry ----

    static void retrySucceeds() throws Exception {
        AtomicInteger n = new AtomicInteger();
        List<Duration> sleeps = new ArrayList<>();
        RetryPolicy r = new RetryPolicy(3, Duration.ofMillis(100), Duration.ofSeconds(1),
                e -> e instanceof LlmClient.LlmUnavailableException, sleeps::add, new Random(1));
        String out = r.call(() -> {
            if (n.incrementAndGet() < 3) throw new LlmClient.LlmUnavailableException("timeout");
            return "ok";
        });
        eq("ok", out);
        eq(2, sleeps.size());
    }

    static void retrySkipsNonRetryable() {
        AtomicInteger n = new AtomicInteger();
        RetryPolicy r = new RetryPolicy(5, Duration.ofMillis(1), Duration.ofMillis(1),
                e -> e instanceof LlmClient.LlmUnavailableException, d -> {}, new Random(1));
        throwsType(IllegalArgumentException.class, () -> r.call(() -> {
            n.incrementAndGet();
            throw new IllegalArgumentException("bad request");
        }));
        eq(1, n.get());
    }

    static void retryDelayCapped() {
        RetryPolicy r = new RetryPolicy(10, Duration.ofMillis(100), Duration.ofMillis(800),
                e -> true, d -> {}, new Random(3));
        for (int attempt = 1; attempt <= 10; attempt++) {
            long cap = Math.min(800, 100L << (attempt - 1));
            long d = r.delayFor(attempt).toMillis();
            check(d >= 0 && d <= cap, "delay " + d + " outside [0," + cap + "] at attempt " + attempt);
        }
    }

    // ---- budget ----

    static void budgetBlocks() throws Exception {
        TokenBudget b = new TokenBudget(30);
        LlmClient c = b.wrap(p -> "x".repeat(40)); // 10 tokens out
        c.complete("12345678"); // 2 in + 10 out
        eq(12, b.used());
        c.complete("12345678");
        eq(24, b.used());
        throwsType(TokenBudget.BudgetExceededException.class, () -> c.complete("12345678"));
        eq(26, b.used()); // prompt was charged, the oversized response was not
    }

    // ---- json + schema ----

    @SuppressWarnings("unchecked")
    static void jsonParses() {
        Map<String, Object> m = (Map<String, Object>) Json.parse(
                "{\"a\": [1, 2.5, -3e2], \"b\": {\"c\": \"q\\\"uote\\n\"}, \"d\": true, \"e\": null}");
        eq(List.of(1.0, 2.5, -300.0), m.get("a"));
        eq("q\"uote\n", ((Map<String, Object>) m.get("b")).get("c"));
        eq(true, m.get("d"));
        check(m.containsKey("e") && m.get("e") == null, "null value kept");
    }

    static void jsonRejectsGarbage() {
        throwsType(Json.ParseException.class, () -> Json.parse("{\"a\":1} trailing"));
        throwsType(Json.ParseException.class, () -> Json.parse("{a:1}"));
        throwsType(Json.ParseException.class, () -> Json.parse("[1,2"));
    }

    static void schemaErrors() {
        OutputSchema s = new OutputSchema()
                .required("name", OutputSchema.Type.STRING)
                .required("score", OutputSchema.Type.NUMBER);
        OutputSchema.Result r = s.validate("{\"score\":\"high\",\"extra\":1}");
        check(!r.valid(), "should be invalid");
        eq(List.of("missing required field 'name'", "field 'score' should be number", "unexpected field 'extra'"), r.errors());
    }

    static void schemaFenceAndEnum() {
        OutputSchema s = new OutputSchema().oneOf("label", "spam", "ham");
        check(s.validate("```json\n{\"label\":\"spam\"}\n```").valid(), "fenced JSON accepted");
        OutputSchema.Result bad = s.validate("{\"label\":\"eggs\"}");
        check(!bad.valid() && bad.errors().get(0).contains("must be one of [ham, spam]"), "enum enforced: " + bad.errors());
    }

    static void schemaRepair() throws Exception {
        OutputSchema s = new OutputSchema().required("ok", OutputSchema.Type.BOOLEAN);
        List<String> prompts = new ArrayList<>();
        LlmClient c = p -> {
            prompts.add(p);
            return prompts.size() == 1 ? "{\"ok\":\"yes\"}" : "{\"ok\":true}";
        };
        eq(Map.of("ok", true), s.completeValidated(c, "Is it ok?", 1));
        check(prompts.get(1).contains("field 'ok' should be boolean"), "error fed back to model");
    }

    static void schemaGivesUp() {
        OutputSchema s = new OutputSchema().required("ok", OutputSchema.Type.BOOLEAN);
        AtomicInteger n = new AtomicInteger();
        throwsType(OutputSchema.InvalidOutputException.class,
                () -> s.completeValidated(p -> { n.incrementAndGet(); return "nope"; }, "?", 2));
        eq(3, n.get());
    }

    // ---- idempotency ----

    static void keyStable() {
        eq(IdempotentToolExecutor.key("r1", 2, "t", Map.of("a", 1, "b", 2)),
           IdempotentToolExecutor.key("r1", 2, "t", Map.of("b", 2, "a", 1)));
        check(!IdempotentToolExecutor.key("r1", 2, "t", Map.of("a", 1))
                .equals(IdempotentToolExecutor.key("r1", 3, "t", Map.of("a", 1))), "step changes key");
    }

    static void idempotentReplay() throws Exception {
        AtomicInteger writes = new AtomicInteger();
        Tool t = Tool.of("send_email", Tool.Effect.WRITE, a -> "msg-" + writes.incrementAndGet());
        IdempotentToolExecutor ex = new IdempotentToolExecutor(new IdempotentToolExecutor.InMemoryStore());
        IdempotentToolExecutor.Outcome first = ex.execute("run", 1, t, Map.of("to", "a@b.c"));
        IdempotentToolExecutor.Outcome second = ex.execute("run", 1, t, Map.of("to", "a@b.c"));
        eq("msg-1", first.result());
        eq("msg-1", second.result());
        check(second.replayed(), "second call marked as replayed");
        eq(1, writes.get());
    }

    static void idempotentConcurrent() throws Exception {
        AtomicInteger writes = new AtomicInteger();
        Tool t = Tool.of("charge", Tool.Effect.WRITE, a -> { Thread.sleep(20); return writes.incrementAndGet(); });
        IdempotentToolExecutor ex = new IdempotentToolExecutor(new IdempotentToolExecutor.InMemoryStore());
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<java.util.concurrent.Future<Object>> fs = new ArrayList<>();
        for (int i = 0; i < 8; i++) fs.add(pool.submit(() -> { go.await(); return ex.execute("run", 1, t, Map.of("amt", 5)).result(); }));
        go.countDown();
        for (var f : fs) eq(1, f.get());
        pool.shutdown();
        eq(1, writes.get());
    }

    // ---- permissions + approval + runner ----

    static GuardedToolRunner runner(ApprovalGate gate, AgentTrace trace, AtomicInteger refunds) {
        Tool read = Tool.of("read_ledger", Tool.Effect.READ, a -> "balance=100");
        Tool refund = Tool.of("refund", Tool.Effect.IRREVERSIBLE, a -> "refund-" + refunds.incrementAndGet());
        ToolPermissions p = new ToolPermissions().grant("teller", "read_ledger", "refund").grant("analyst", "read_ledger");
        return new GuardedToolRunner(p, gate, new IdempotentToolExecutor(new IdempotentToolExecutor.InMemoryStore()), trace, read, refund);
    }

    static void permissionsDeny() {
        AtomicInteger refunds = new AtomicInteger();
        GuardedToolRunner r = runner(new ApprovalGate(), new AgentTrace("t", Clock.systemUTC()), refunds);
        check(r.call("analyst", 1, "refund", Map.of("amt", 5), "x") instanceof GuardedToolRunner.Blocked, "analyst blocked");
        check(r.call("nobody", 1, "read_ledger", Map.of(), "x") instanceof GuardedToolRunner.Blocked, "unknown agent blocked");
        check(r.call("analyst", 1, "read_ledger", Map.of(), "x") instanceof GuardedToolRunner.Executed, "analyst can read");
        throwsType(ToolPermissions.PermissionDeniedException.class, () -> { new ToolPermissions().check("a", "b"); return null; });
        eq(0, refunds.get());
    }

    static void approvalHolds() {
        AtomicInteger refunds = new AtomicInteger();
        ApprovalGate gate = new ApprovalGate();
        GuardedToolRunner r = runner(gate, new AgentTrace("t", Clock.systemUTC()), refunds);
        GuardedToolRunner.Result res = r.call("teller", 1, "refund", Map.of("amt", 5), "damaged item");
        check(res instanceof GuardedToolRunner.Held, "held");
        eq(0, refunds.get());
        String id = ((GuardedToolRunner.Held) res).approvalId();
        check(r.resume(id) instanceof GuardedToolRunner.Blocked, "pending is not run");
        gate.approve(id, "reviewer");
        eq("refund-1", ((GuardedToolRunner.Executed) r.resume(id)).value());
        GuardedToolRunner.Executed again = (GuardedToolRunner.Executed) r.resume(id);
        check(again.replayed(), "second resume is a replay");
        eq(1, refunds.get());
    }

    static void approvalRejected() {
        AtomicInteger refunds = new AtomicInteger();
        ApprovalGate gate = new ApprovalGate();
        GuardedToolRunner r = runner(gate, new AgentTrace("t", Clock.systemUTC()), refunds);
        String id = ((GuardedToolRunner.Held) r.call("teller", 1, "refund", Map.of("amt", 5), "why")).approvalId();
        gate.reject(id, "reviewer");
        check(r.resume(id) instanceof GuardedToolRunner.Blocked, "rejected stays blocked");
        throwsType(IllegalStateException.class, () -> { gate.approve(id, "someone"); return null; });
        eq(0, refunds.get());
    }

    static void approvalNeedsReason() {
        throwsType(IllegalArgumentException.class, () -> new ApprovalGate().submit("a", "t", Map.of(), " "));
    }

    static void traceRecords() {
        AgentTrace trace = new AgentTrace("run-9", Clock.systemUTC());
        GuardedToolRunner r = runner(new ApprovalGate(), trace, new AtomicInteger());
        r.call("analyst", 1, "read_ledger", Map.of(), "check");
        r.call("analyst", 2, "refund", Map.of(), "try");
        r.call("teller", 3, "refund", Map.of("amt", 1), "approved by policy");
        eq(List.of(AgentTrace.Kind.TOOL_CALL, AgentTrace.Kind.TOOL_RESULT, AgentTrace.Kind.TOOL_CALL,
                   AgentTrace.Kind.BLOCKED, AgentTrace.Kind.TOOL_CALL, AgentTrace.Kind.HELD_FOR_APPROVAL),
           trace.events().stream().map(AgentTrace.Event::kind).toList());
        check(trace.events().stream().allMatch(e -> e.runId().equals("run-9")), "run id on every event");
    }

    // ---- prompts, evals, limiter ----

    static void promptRollback() {
        PromptRegistry p = new PromptRegistry();
        eq(1, p.publish("x", "v1 {{q}}"));
        eq(2, p.publish("x", "v2 {{q}}"));
        eq("v2 hi", p.render("x", Map.of("q", "hi")));
        eq(1, p.rollback("x"));
        eq("v1 hi", p.render("x", Map.of("q", "hi")));
        throwsType(IllegalStateException.class, () -> p.rollback("x"));
        throwsType(IllegalArgumentException.class, () -> p.render("x", Map.of()));
    }

    static void evalPassRate() {
        EvalSuite s = new EvalSuite()
                .add("a", "1", "one", "one"::equals)
                .add("b", "2", "two", "two"::equals)
                .add("c", "3", "three", "three"::equals)
                .add("d", "boom", "no error", x -> true);
        LlmClient c = p -> switch (p) {
            case "1" -> "one";
            case "2" -> "two";
            case "boom" -> throw new LlmClient.LlmUnavailableException("down");
            default -> "?";
        };
        EvalSuite.Report r = s.run(c);
        eq(2L, r.passed());
        eq(List.of("c", "d"), r.failures().stream().map(EvalSuite.CaseResult::id).toList());
        EvalSuite.assertPassRate(r, 0.5);
        throwsType(AssertionError.class, () -> { EvalSuite.assertPassRate(r, 0.75); return null; });
    }

    static void limiterCaps() throws Exception {
        ConcurrencyLimiter lim = new ConcurrencyLimiter(2, Duration.ofMillis(50));
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        LlmClient slow = lim.wrap(p -> { started.countDown(); release.await(); return "done"; });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        var f1 = pool.submit(() -> slow.complete("a"));
        var f2 = pool.submit(() -> slow.complete("b"));
        started.await();
        eq(0, lim.available());
        throwsType(LlmClient.LlmUnavailableException.class, () -> slow.complete("c"));
        release.countDown();
        eq("done", f1.get());
        eq("done", f2.get());
        pool.shutdown();
        eq(2, lim.available());
    }

    // ---- tiny test harness ----

    @FunctionalInterface interface Body { void run() throws Exception; }

    static void test(String name, Body body) {
        try {
            body.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable t) {
            failed.add(name + ": " + t);
            System.out.println("FAIL " + name + ": " + t);
        }
    }

    static void eq(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("expected <" + expected + "> but was <" + actual + ">");
        }
    }

    static void check(boolean cond, String msg) { if (!cond) throw new AssertionError(msg); }

    static void throwsType(Class<? extends Throwable> type, java.util.concurrent.Callable<?> c) {
        try {
            c.call();
        } catch (Throwable t) {
            if (type.isInstance(t)) return;
            throw new AssertionError("expected " + type.getSimpleName() + " but got " + t);
        }
        throw new AssertionError("expected " + type.getSimpleName() + " but nothing was thrown");
    }

    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");
        void advance(Duration d) { now = now.plus(d); }
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
