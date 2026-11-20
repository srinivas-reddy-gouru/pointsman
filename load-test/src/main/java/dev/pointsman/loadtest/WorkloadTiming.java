package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.LongSupplier;

/** Generator-owned planned interval, lifecycle checkpoints and sealed outcome identity. */
final class WorkloadTiming {
    record Tick(long scheduledAtMs, long scheduledElapsedNs) { }
    private final Path file;
    private final LongSupplier wall, nano;
    private final long startMs, originNs, durationMs;
    private final Map<String, Object> receipt = new LinkedHashMap<>();
    private boolean stopped, drained, sealed;

    WorkloadTiming(Path file, String runId, long durationMs, String policyHash) throws IOException {
        this(file, runId, durationMs, policyHash, System::currentTimeMillis, System::nanoTime);
    }
    WorkloadTiming(Path file, String runId, long durationMs, String policyHash,
                   LongSupplier wall, LongSupplier nano) throws IOException {
        if (durationMs <= 0 || durationMs > 26 * 60 * 60 * 1000L) throw new IllegalArgumentException("Invalid duration");
        if (Files.exists(file)) throw new IOException("Refusing an existing workload timing receipt");
        this.file = file;this.wall = wall;this.nano = nano;this.durationMs = durationMs;
        startMs = wall.getAsLong();originNs = nano.getAsLong();
        receipt.put("version", 1);receipt.put("run_id", runId);receipt.put("policy_sha256", policyHash);
        receipt.put("pass", false);receipt.put("state", "STARTED");
        receipt.put("start_wall_ms", startMs);receipt.put("requested_duration_ms", durationMs);
        receipt.put("planned_end_wall_ms", Math.addExact(startMs, durationMs));
        receipt.put("schedule_time_semantics", "start-wall anchored monotonic tick time; no tick at/after planned end");
        receipt.put("started", checkpoint());publish();
    }
    long startWallMs() { return startMs; }
    long elapsedNs() { return nano.getAsLong() - originNs; }
    synchronized Tick tick() {
        if (stopped) return null;
        long elapsed = elapsedNs();
        if (elapsed < 0) throw new IllegalStateException("Monotonic clock reversed");
        if (elapsed >= durationMs * 1_000_000L) return null;
        return new Tick(startMs + elapsed / 1_000_000L, elapsed);
    }
    String columns(Tick tick, long actualStartNano) {
        if (tick == null) throw new IllegalArgumentException("Measured request lacks admitted tick");
        return "," + tick.scheduledAtMs() + "," + tick.scheduledElapsedNs() + "," + (actualStartNano - originNs);
    }
    synchronized void tickerStopped(long scheduled) throws IOException {
        if (stopped || elapsedNs() < durationMs * 1_000_000L) throw new IllegalStateException("Early/duplicate ticker stop");
        stopped = true;receipt.put("state", "TICKER_STOPPED");receipt.put("scheduled", scheduled);
        receipt.put("ticker_stopped", checkpoint());publish();
    }
    synchronized void clientsDrained(long started, long completed, long inFlight) throws IOException {
        if (!stopped || drained || started != (long)receipt.get("scheduled") || completed != started || inFlight != 0)
            throw new IllegalStateException("Client population not drained exactly");
        drained = true;receipt.put("state", "CLIENTS_DRAINED");receipt.put("started_count", started);
        receipt.put("completed", completed);receipt.put("in_flight", inFlight);
        receipt.put("clients_drained", checkpoint());publish();
    }
    synchronized boolean finish(boolean ledgerConverged, String outcomeProblem, Path outcomes) throws Exception {
        if (!drained || sealed) throw new IllegalStateException("Missing client drain or duplicate seal");
        sealed = true;
        receipt.put("ledger_converged", ledgerConverged);receipt.put("outcome_problem", outcomeProblem);
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(outcomes)) {
            byte[] bytes = new byte[65536];int n;
            while ((n = input.read(bytes)) != -1) hash.update(bytes, 0, n);
        }
        receipt.put("client_outcomes_sha256", HexFormat.of().formatHex(hash.digest()));
        boolean pass = ledgerConverged && outcomeProblem == null && (long)receipt.get("scheduled") > 0;
        receipt.put("state", "SEALED");receipt.put("pass", pass);receipt.put("sealed", checkpoint());publish();
        return pass;
    }
    private Map<String, Long> checkpoint() {
        return Map.of("wall_ms", wall.getAsLong(), "elapsed_ns", elapsedNs());
    }
    private void publish() throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".new");
        Files.writeString(temporary, new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(receipt) + "\n");
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
