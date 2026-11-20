package dev.pointsman.gateway.routing.jev;

import java.util.ArrayDeque;
import java.util.function.LongSupplier;

/** Process-local rolling RPM, lifetime attempt cap, bulkhead and single half-open probe. */
final class JevAdmission {
    record Ticket(long generation, boolean probe) { }
    record Result(Ticket ticket, String refusal) { }
    private final JevProperties p;
    private final LongSupplier clock;
    private final ArrayDeque<Long> calls = new ArrayDeque<>();
    private long total, generation, openedAt;
    private int active, failures;
    private boolean open, probing;

    JevAdmission(JevProperties p, LongSupplier clock) { this.p = p; this.clock = clock; }

    synchronized Result enter() {
        long now = clock.getAsLong();
        if (total >= p.maxCallsPerProcess()) return new Result(null, "call_limit");
        if (active >= p.maxConcurrent()) return new Result(null, "capacity");
        if (open && (probing || now - openedAt < p.breakerOpenMs() * 1_000_000L))
            return new Result(null, "circuit_open");
        while (!calls.isEmpty() && now - calls.peekFirst() >= 60_000_000_000L) calls.removeFirst();
        if (calls.size() >= p.requestsPerMinute()) return new Result(null, "rate_limit");
        calls.addLast(now);total++;active++;
        boolean probe = open;
        if (probe) probing = true;
        return new Result(new Ticket(generation, probe), null);
    }

    synchronized void finish(Ticket ticket, boolean healthy) {
        active--;
        if (ticket.generation() != generation) return; // Late completions cannot close a newer outage.
        if (ticket.probe()) {
            probing = false;generation++;
            if (healthy) { open = false;failures = 0; }
            else openedAt = clock.getAsLong();
        } else if (healthy) failures = 0;
        else if (++failures >= p.breakerFailures()) {
            open = true;probing = false;openedAt = clock.getAsLong();generation++;
        }
    }
}
