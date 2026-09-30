package dev.pointsman.gateway.tenancy;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only journal events for the refusal-path barrier tests (follow-up 3, 28 Sep 2026). They use the store's test
 *  gate, which is a no-op in production: {@code admissionRefused} fires at each typed admission refusal, before the
 *  refusal is thrown. The flush gate runs inside a record write's permit, before its force. */
public final class JournalBarriers {
    private JournalBarriers() { }

    /** At the FIRST typed admission refusal, free the saturation's held place - synchronously, before the refused caller
     *  can make any further journal attempt - so a later attempt would be ADMITTED and then wait for a stalled permit.
     *  Returns the running count of refusals seen. */
    public static AtomicInteger freeHeldPlaceAtFirstRefusal(UsageJournal journal, JournalSaturation saturation) {
        AtomicInteger refusals = new AtomicInteger();
        journal.epochGate((point, path) -> {
            if (point.equals("admissionRefused") && refusals.incrementAndGet() == 1) saturation.freeHeldPlace();
        });
        return refusals;
    }

    /** The next {@code n} record writes fail at their flush with a real IOException - an ordinary journal I/O failure
     *  (a partially written temporary record), NOT an admission refusal. Replay never writes, so only request records
     *  reach the flush. */
    public static AtomicInteger failNextFlushes(UsageJournal journal, int n) {
        AtomicInteger failed = new AtomicInteger();
        journal.flushGate(base -> {
            if (failed.get() < n) {
                failed.incrementAndGet();
                JournalBarriers.<RuntimeException>sneaky(new IOException("test: injected journal I/O failure at flush"));
            }
        });
        return failed;
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneaky(Throwable t) throws E { throw (E) t; }

    public static void clear(UsageJournal journal) {
        journal.epochGate((point, path) -> { });
        journal.flushGate(base -> { });
    }
}
