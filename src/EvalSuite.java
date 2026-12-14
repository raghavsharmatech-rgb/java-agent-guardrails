package guardrails;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Unit tests -> evals.
 *
 * A golden set of real inputs, each with a check for what a good answer looks like.
 * Plain code checks first (valid JSON, right label); an LLM judge can be plugged in as just another check.
 * Run it on every prompt or model change and compare the pass rate before and after.
 */
public final class EvalSuite {

    public record Case(String id, String input, Predicate<String> check, String expectation) {}

    public record CaseResult(String id, boolean passed, String output, String expectation) {}

    public record Report(List<CaseResult> results) {
        public long passed() { return results.stream().filter(CaseResult::passed).count(); }
        public double passRate() { return results.isEmpty() ? 0 : (double) passed() / results.size(); }
        public List<CaseResult> failures() { return results.stream().filter(r -> !r.passed()).toList(); }

        public String summary() {
            StringBuilder b = new StringBuilder(String.format("%d/%d passed (%.0f%%)%n", passed(), results.size(), passRate() * 100));
            for (CaseResult r : results) {
                b.append(r.passed() ? "  PASS " : "  FAIL ").append(r.id());
                if (!r.passed()) b.append(": expected ").append(r.expectation()).append(", got ").append(r.output());
                b.append('\n');
            }
            return b.toString();
        }
    }

    private final List<Case> cases = new ArrayList<>();

    public EvalSuite add(String id, String input, String expectation, Predicate<String> check) {
        cases.add(new Case(id, input, check, expectation));
        return this;
    }

    public Report run(LlmClient client) {
        List<CaseResult> out = new ArrayList<>();
        for (Case c : cases) {
            String output;
            boolean ok;
            try {
                output = client.complete(c.input());
                ok = c.check().test(output);
            } catch (Exception e) {
                output = "ERROR: " + e.getMessage();
                ok = false;
            }
            out.add(new CaseResult(c.id(), ok, output, c.expectation()));
        }
        return new Report(out);
    }

    /** Fails the build if the pass rate drops below the threshold, like a failing test suite would. */
    public static void assertPassRate(Report r, double min) {
        if (r.passRate() < min) {
            throw new AssertionError(String.format("Eval pass rate %.0f%% is below %.0f%%%n%s",
                    r.passRate() * 100, min * 100, r.summary()));
        }
    }
}
