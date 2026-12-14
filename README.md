# java-agent-guardrails

![build](https://github.com/raghavsharmatech-rgb/java-agent-guardrails/actions/workflows/build.yml/badge.svg)
![java](https://img.shields.io/badge/Java-21-orange)
![deps](https://img.shields.io/badge/dependencies-0-brightgreen)

**Backend patterns you already know, applied to LLM agents.** Zero dependencies, plain Java 21, 23 tests.

I spent 5 years writing Java before building AI agents. Most of what keeps an agent safe in production is not new. It's the same engineering you'd put around any unreliable downstream service. The only new part: one component sometimes makes things up, so you treat its output like untrusted input.

This repo turns that idea into working code. Each class is one backend pattern mapped to its agent version:

| Backend pattern | Agent version | Class |
|---|---|---|
| Circuit breaker | Model fallback when the LLM is down or slow | [`ModelFallback`](src/ModelFallback.java) |
| Retry with backoff | Retries with exponential backoff and full jitter | [`RetryPolicy`](src/RetryPolicy.java) |
| Rate limiter | Token budget per agent run | [`TokenBudget`](src/TokenBudget.java) |
| DTO validation | Structured output schema, with a repair loop that feeds errors back to the model | [`OutputSchema`](src/OutputSchema.java) |
| Idempotent endpoints | Idempotent tool calls, with the key built by the harness (never the model) | [`IdempotentToolExecutor`](src/IdempotentToolExecutor.java) |
| Role-based access | Tool permissions scoped per agent, deny by default | [`ToolPermissions`](src/ToolPermissions.java) |
| Maker-checker | Human approval for irreversible actions, with the reason shown to the reviewer | [`ApprovalGate`](src/ApprovalGate.java) |
| MDC / distributed tracing | Agent trace of every tool call and guardrail decision | [`AgentTrace`](src/AgentTrace.java) |
| Feature flags | Prompt versions you can roll back | [`PromptRegistry`](src/PromptRegistry.java) |
| Unit tests | Evals: a golden set with a pass rate you can gate on | [`EvalSuite`](src/EvalSuite.java) |
| Thread pool limits | Max parallel LLM calls | [`ConcurrencyLimiter`](src/ConcurrencyLimiter.java) |

[`GuardedToolRunner`](src/GuardedToolRunner.java) ties the tool-side pieces into one path: **permission check → approval gate → idempotent execution → trace**. The agent can plan freely; anything that changes state goes through that path.

## Run it

You need only a JDK (21+). No Maven, no API key: the demo uses fake models that fail in realistic ways.

```bash
javac -d out src/*.java test/*.java
java -cp out guardrails.GuardrailsTest   # 23 tests
java -cp out guardrails.Demo             # walk through every guardrail
```

## What the demo shows

A support agent handles a refund. The primary model is down, the output comes back as chatty non-JSON, a timeout causes a retry, and the refund itself can't be undone.

```
=== 1. Circuit breaker -> model fallback ===
call 1 -> {"intent":"refund","confidence":0.71}  circuit=CLOSED
call 2 -> {"intent":"refund","confidence":0.71}  circuit=OPEN

=== 4. DTO validation -> structured output schema ===
first answer rejected: [not valid JSON: Unexpected character 'S' at position 0]
after repair: {action=refund, amount=42.5, reason=item arrived damaged}

=== 5-7. Tool permissions, approval gate, idempotent tool calls, traces ===
Blocked[reason=Agent 'research-agent' is not allowed to call 'issue_refund']
Executed[value=note-881, replayed=false]
Executed[value=note-881, replayed=true]
Held[approvalId=APR-1, reason=Photo shows damaged item; order total matches refund amount]
Executed[value=refund-1, replayed=false]
Executed[value=refund-1, replayed=true]   <- agent retried, no second refund
refunds actually issued: 1

=== 9. Unit tests -> evals ===
3/4 passed (75%)
  PASS refund-1
  PASS refund-2
  PASS ship-1
  FAIL ship-2: expected shipping, got other
```

The eval failure is on purpose. The demo classifier is naive, and the eval is what tells you so. A suite that always passes isn't testing anything.

## Design notes

- **The harness owns the idempotency key.** It's built from run id, step, tool and arguments. If the model generated it, a retry after a re-plan could arrive with a new key and the tool would treat it as a fresh request. The first result is stored with the key, so a retry gets the original answer back instead of an error or a second write. Concurrent duplicates execute once.
- **Timeout after success is the scary case.** The write happened, the response never came back, and the agent retries. A prompt can't prevent that; a stored key can.
- **Approval requests require a reason.** `ApprovalGate.submit` rejects a blank reason, because a reviewer without context is just guessing.
- **Validation errors go back to the model.** `OutputSchema.completeValidated` re-asks with the exact errors, like a 400 response telling the client what to fix, and gives up after a fixed number of repairs.
- **Budgets are charged before the call.** A runaway loop stops at the budget, not at the end of the month's invoice.
- **Everything time-based takes a `Clock` or `Sleeper`**, so tests are deterministic and fast.

## Using it in a real service

This is a reference implementation, kept dependency-free so every line is readable. In a Spring Boot service you'd typically:

- implement `LlmClient` with Spring AI, LangChain4j or the provider SDK
- swap `Json` for Jackson and `InMemoryStore` for a table with a unique key on the idempotency key
- back `ApprovalGate` with a database and a review UI
- send `AgentTrace` events to OpenTelemetry or LangSmith
- run `EvalSuite` in CI and fail the build below a pass-rate threshold

## Background

This started as a [LinkedIn post](https://www.linkedin.com/in/raghav-sharma-ai/recent-activity/all/) mapping Java patterns to their AI versions. The comments added more (idempotency keys owned by the harness, maker-checker approval, per-agent permissions), and they're all in here now. Thanks to everyone who pushed on it.

If you're a backend developer moving into AI, I wrote up what helped me: [From Java backend to AI engineer](https://raghavsharmatech-rgb.github.io/guide.html).

**Raghav Sharma** · AI Engineer · [Portfolio](https://raghavsharmatech-rgb.github.io) · [LinkedIn](https://www.linkedin.com/in/raghav-sharma-ai/)

MIT licensed.
