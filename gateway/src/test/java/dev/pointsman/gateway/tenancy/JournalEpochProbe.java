package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.identity.TestBundles;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import static org.mockito.Mockito.*;

/** Explicit Linux diagnostic entry point; never run by Surefire. Uses the real journal writer.
 * Arguments: NEW_DIRECTORY cleanup|retain [identities=20000] [rps=50]. Retain is a test seam only.
 * Start the external kernel/cgroup sampler before this process. No provider or database is called. */
public final class JournalEpochProbe {
    public static void main(String[] args) throws Exception {
        if (!System.getProperty("os.name").equals("Linux")) throw new IllegalStateException("Linux control only");
        if (args.length < 2 || !(args[1].equals("cleanup") || args[1].equals("retain")))
            throw new IllegalArgumentException("NEW_DIRECTORY cleanup|retain [identities<=20000] [rps]");
        Path root = Path.of(args[0]).toAbsolutePath();
        if (Files.exists(root)) throw new IllegalArgumentException("Use a new, isolated journal directory");
        int requests = args.length > 2 ? Integer.parseInt(args[2]) : 20_000;
        int rps = args.length > 3 ? Integer.parseInt(args[3]) : 50;
        if (requests < 1 || requests > 20_000 || rps < 1 || rps > 1000) throw new IllegalArgumentException("Invalid probe bounds");
        var meters = new SimpleMeterRegistry();
        var repo = mock(UsageEventRepository.class);
        var dispatches = mock(ProviderDispatchRepository.class);
        long started = System.nanoTime(); int upstream = 0;
        try (var journal = new UsageJournal(repo, meters, root.toString(), 10_000)) {
            journal.setDispatchRepository(dispatches);
            if (args[1].equals("retain")) journal.epochGate((point, path) -> {
                if (point.equals("beforeRmdir")) throw new IOException("DIAGNOSTIC: retain empty epoch");
            });
            System.out.println("PROBE_READY pid=" + ProcessHandle.current().pid() + " root=" + root + " arm=" + args[1]);
            for (int i = 0; i < requests; i++) {
                long due = started + i * 1_000_000_000L / rps;
                while (System.nanoTime() < due) LockSupport.parkNanos(due - System.nanoTime());
                UUID request = UUID.randomUUID(), send = UUID.randomUUID();
                boolean provider = i % 20 < 17; // exact 85/15 mix in every complete twenty identities
                if (provider) {
                    upstream++;
                    journal.beginRequest(TestBundles.expiringAt(null), new RequestIdentity(request, "probe-" + i), "model", "provider");
                    journal.beginDispatch(dispatch(send, request, false));
                    journal.settleDispatch(dispatch(send, request, true));
                }
                UsageEvent event = new UsageEvent(null, null, null, UUID.randomUUID(), "model", "provider",
                        10, 20, 30, provider ? new BigDecimal("0.000035") : BigDecimal.ZERO,
                        !provider, null, 200, null, 1L, null, provider ? "UPSTREAM" : "CACHE",
                        provider ? send : null, provider ? "OBSERVED" : "UNKNOWN");
                event.requestIdentity(request, "probe-" + i);
                journal.append(event); journal.replay();
                if (journal.pending() != 0) throw new IllegalStateException("Probe did not drain at identity " + i);
                clearInvocations(repo, dispatches);
                if ((i + 1) % 1000 == 0) System.out.println("PROGRESS identities=" + (i + 1) + " nanos=" + System.nanoTime());
            }
            var removals = meters.find("gateway.usage.journal.epoch_removals").counter();
            double removed = removals == null ? 0 : removals.count();
            if (args[1].equals("retain") && removed != 0) throw new IllegalStateException("Control removed an epoch");
            if (args[1].equals("cleanup") && requests >= 4096 && removed < 1) throw new IllegalStateException("Cleanup was not exercised");
            System.out.println("PROBE_COMPLETE identities=" + requests + " upstream=" + upstream + " cache=" + (requests - upstream)
                    + " pending=" + journal.pending() + " removed=" + removed + " elapsed_ns=" + (System.nanoTime() - started));
        }
    }
    private static ProviderDispatch dispatch(UUID send, UUID request, boolean observed) {
        return new ProviderDispatch(send, request, 1, 1, 1, null, null, null, UUID.randomUUID(),
                "provider", "model", null, false, Instant.now(), observed ? Instant.now() : null,
                observed ? ProviderDispatch.Outcome.OBSERVED : ProviderDispatch.Outcome.UNKNOWN,
                observed ? 200 : null, null, observed ? 10 : null, observed ? 20 : null,
                observed ? new BigDecimal("0.000035") : null, observed ? "OBSERVED" : "UNKNOWN");
    }
}
