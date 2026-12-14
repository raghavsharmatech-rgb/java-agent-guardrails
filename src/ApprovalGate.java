package guardrails;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Maker-checker -> human approval for irreversible tool calls.
 *
 * The agent proposes; a person approves. Each request carries the reason it was held,
 * because without the reason on screen the reviewer is just guessing.
 */
public final class ApprovalGate {

    public enum Status { PENDING, APPROVED, REJECTED }

    public static final class Request {
        public final String id;
        public final String agent;
        public final String tool;
        public final Map<String, Object> args;
        public final String reason;
        private Status status = Status.PENDING;
        private String reviewer;

        Request(String id, String agent, String tool, Map<String, Object> args, String reason) {
            this.id = id;
            this.agent = agent;
            this.tool = tool;
            this.args = Map.copyOf(args);
            this.reason = reason;
        }

        public Status status() { return status; }
        public String reviewer() { return reviewer; }

        @Override public String toString() {
            return id + " [" + status + "] " + agent + " wants " + tool + args + " because: " + reason;
        }
    }

    private final Map<String, Request> requests = new LinkedHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();

    public synchronized Request submit(String agent, String tool, Map<String, Object> args, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("An approval request needs a reason the reviewer can read");
        }
        String id = "APR-" + seq.incrementAndGet();
        Request r = new Request(id, agent, tool, args, reason);
        requests.put(id, r);
        return r;
    }

    public synchronized void approve(String id, String reviewer) { decide(id, reviewer, Status.APPROVED); }
    public synchronized void reject(String id, String reviewer) { decide(id, reviewer, Status.REJECTED); }

    private void decide(String id, String reviewer, Status s) {
        Request r = requests.get(id);
        if (r == null) throw new IllegalArgumentException("Unknown request " + id);
        if (r.status != Status.PENDING) throw new IllegalStateException(id + " was already " + r.status);
        r.status = s;
        r.reviewer = reviewer;
    }

    public synchronized List<Request> pending() {
        List<Request> out = new ArrayList<>();
        for (Request r : requests.values()) if (r.status == Status.PENDING) out.add(r);
        return out;
    }

    public synchronized Request get(String id) { return requests.get(id); }
}
