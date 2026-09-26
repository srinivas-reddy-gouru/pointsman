package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.JsonNode;
import org.HdrHistogram.Histogram;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * FAULT QUALIFICATION: one injected dependency fault per run, with expected outcomes of its own.
 *
 * <p>The soak's gates cannot express this: a soak fails on any refusal, while a fault run REQUIRES refusals of a
 * particular shape and requires them to stop when the fault is removed. Two identities run side by side for the whole
 * run - a CAPPED key (the soak's: an organisation budget and a key budget, both blocking cost rules) and an UNCAPPED key
 * (an organisation with no budget, verified to have no cost rule at all). What the capped class must do under the fault
 * is the fault's business; the uncapped class must keep being served in every fault, because rate limits and the routing
 * path fail open.
 *
 * <p>The DRIVER owns the schedule and the fault: it writes {@code none}, {@code active} or {@code removed} into the
 * marker file, and this scenario labels every completed request with the marker it saw at completion. That keeps one
 * clock (the driver's) instead of two that drift.
 *
 * <p>Before the load, the ledger is seeded with {@code LEDGER_ROWS} rows in the current calendar month on the capped
 * identity, so the historical spend sums a budget outage used to run would be expensive - that is the regression this
 * qualifies (review of the 15 September stores smoke: those sums held every pooled database connection).
 */
public final class FaultScenario {

    static final String GATEWAY_A = SoakScenario.GATEWAY_A;
    static final String GATEWAY_B = SoakScenario.GATEWAY_B;

    static final int RPS = Integer.parseInt(SoakScenario.env("RPS", "200"));
    static final int WARMUP_SECONDS = Integer.parseInt(SoakScenario.env("FAULT_WARMUP_SECONDS", "120"));
    static final int STEADY_SECONDS = Integer.parseInt(SoakScenario.env("FAULT_STEADY_SECONDS", "60"));
    static final int FAULT_SECONDS = Integer.parseInt(SoakScenario.env("FAULT_SECONDS", "120"));
    static final int RECOVERY_SECONDS = Integer.parseInt(SoakScenario.env("FAULT_RECOVERY_SECONDS", "180"));
    static final long LEDGER_ROWS = Long.parseLong(SoakScenario.env("LEDGER_ROWS", "5000000"));
    static final Path MARKER = Path.of(SoakScenario.env("FAULT_MARKER_FILE", "out/fault-marker"));
    /** What the capped class must do while the fault is active: refused-503 (counter store faults) or served. */
    static final String CAPPED_UNDER_FAULT = SoakScenario.env("CAPPED_UNDER_FAULT", "refused-503");
    /** The refusal the capped class must carry while refused, as an error code in the body. */
    static final String EXPECTED_CODE = SoakScenario.env("EXPECTED_REFUSAL_CODE", "budget_unverifiable");
    /**
     * The counter store's command deadline the gateway runs with (REDIS_COUNTER_COMMAND_TIMEOUT_MS, shipped 1000 ms since
     * 26 September 2026; 250 ms before). A capped request caught at the start of a counter fault waits out this deadline
     * before it is refused, so refusal latency is judged against it.
     */
    static final long COUNTER_DEADLINE_MS = Long.parseLong(SoakScenario.env("REDIS_COUNTER_COMMAND_TIMEOUT_MS", "1000"));
    /**
     * Refusals under a counter-store fault must come back BOUNDED: p99 at most the counter deadline plus 500 ms (owner
     * ruling of 26 September 2026, v1 qualification gate 7). Until then the bound was a fixed 1000 ms, four times the old
     * 250 ms deadline; with the 1000 ms deadline the timed-out requests measured p99 1030-1031 ms and that fixed bound no
     * longer said anything about hanging. REFUSAL_P99_MS still overrides it explicitly.
     */
    static final long REFUSAL_P99_MS = Long.parseLong(SoakScenario.env("REFUSAL_P99_MS", Long.toString(COUNTER_DEADLINE_MS + 500)));
    /** Latency both classes must be back inside once the estate has settled. Serving again slowly is not recovery. */
    static final long SETTLED_P99_MS = Long.parseLong(SoakScenario.env("SETTLED_P99_MS", "5000"));
    static final long RECOVERY_WITHIN_MS = Long.parseLong(SoakScenario.env("RECOVERY_WITHIN_MS", "30000"));
    static final double MIN_SUCCESS = 0.99;

    /**
     * How long after the fault is removed the run still counts as settling. Recovery is not instant by design: with
     * {@code store-checks=enforce} a counter-store outage also fails the store checks, and budgeted traffic stays
     * refused until the next scheduled check passes - up to one check interval (the counter-pause rehearsal settled in
     * about 20 s, the last refusal 20.1 s after the unpause). The gate is therefore two-part: a first success inside
     * {@link #RECOVERY_WITHIN_MS}, then near-perfect service once settled, rather than one blunt average that counts
     * the settling window as failure.
     */
    static final long SETTLE_ALLOWANCE_MS = Long.parseLong(SoakScenario.env("SETTLE_ALLOWANCE_MS", "30000"));

    /** Phase labels: what the driver had done when a request completed. RECOVERY splits at the settle allowance. */
    enum Phase { WARMUP, STEADY, FAULT, RECOVERY_SETTLING, RECOVERY_SETTLED }

    enum Class_ { CAPPED, UNCAPPED }

    record Key(String value, UUID id) { }

    static volatile Key capped;
    static volatile Key uncapped;
    static volatile String cappedOrgId;

    /** Per phase and class: statuses, the code seen on refusals, latencies. */
    static final Map<String, ConcurrentHashMap<Integer, AtomicLong>> statuses = new ConcurrentHashMap<>();
    static final Map<String, ConcurrentHashMap<String, AtomicLong>> codes = new ConcurrentHashMap<>();
    static final Map<String, Histogram> latencies = new ConcurrentHashMap<>();
    /** When the LOAD started - set after the ledger seed, so warmup is not mislabelled by the seeding time. */
    static volatile long startedAtMillis;
    static final AtomicLong inFlight = new AtomicLong();
    static final AtomicReference<String> markerNow = new AtomicReference<>("none");
    static final AtomicLong faultRemovedAtMillis = new AtomicLong();
    static final AtomicLong firstCappedSuccessAfterRecovery = new AtomicLong();
    /** First capped 2xx after removal, PER REPLICA. One gateway recovering does not vouch for the other: in the
     *  16 September latency run BOTH were refusing everything at the auth filter, and only an estate-wide number
     *  was gated, so a half-recovered estate would have read as recovered. */
    static final Map<String, AtomicLong> firstCappedSuccessByReplica = new ConcurrentHashMap<>();
    static final AtomicLong clientSuccesses = new AtomicLong();

    public static void main(String[] args) {
        int exit = 0;
        try {
            exit = new FaultScenario().run() ? 0 : 1;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log("FAULT RUN ABORTED: interrupted");
            exit = 2;
        } catch (Exception failure) {
            log("FAULT RUN ABORTED: " + failure);
            failure.printStackTrace(System.out);
            exit = 2;
        }
        log("exit code " + exit);
        System.exit(exit);
    }

    private boolean run() throws Exception {
        log("fault config: RPS=%d warmup=%ds steady=%ds fault=%ds recovery=%ds ledger_rows=%d capped_under_fault=%s"
                .formatted(RPS, WARMUP_SECONDS, STEADY_SECONDS, FAULT_SECONDS, RECOVERY_SECONDS, LEDGER_ROWS,
                        CAPPED_UNDER_FAULT));
        SoakScenario.waitForHealth(GATEWAY_A);
        SoakScenario.waitForHealth(GATEWAY_B);
        SoakScenario.ensureSetup();
        capped = new Key(SoakScenario.apiKey, SoakScenario.apiKeyId);
        cappedOrgId = orgOf(SoakScenario.apiKeyId);
        uncapped = issueUncappedKey();
        assertClassesAreWhatTheySay();
        seedLedger();

        ScheduledExecutorService markerPoll = Executors.newSingleThreadScheduledExecutor(daemon("fault-marker"));
        markerPoll.scheduleAtFixedRate(FaultScenario::readMarker, 0, 200, TimeUnit.MILLISECONDS);
        var vthreads = Executors.newVirtualThreadPerTaskExecutor();
        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(daemon("fault-ticker"));
        AtomicLong sent = new AtomicLong();
        try {
            startedAtMillis = System.currentTimeMillis();
            long periodNanos = 1_000_000_000L / RPS;
            ticker.scheduleAtFixedRate(() -> vthreads.submit(() -> fire(sent.incrementAndGet())),
                    0, periodNanos, TimeUnit.NANOSECONDS);
            long total = WARMUP_SECONDS + STEADY_SECONDS + FAULT_SECONDS + RECOVERY_SECONDS;
            log("load running for %ds; the driver owns the fault schedule through %s".formatted(total, MARKER));
            Thread.sleep(Duration.ofSeconds(total));
        } finally {
            ticker.shutdownNow();
            quiesce();
            markerPoll.shutdownNow();
            vthreads.shutdownNow();
        }
        return report();
    }

    // ── identity ────────────────────────────────────────────────────────────────

    private static String basicAuth() {
        return "Basic " + Base64.getEncoder().encodeToString(
                (SoakScenario.ADMIN_USER + ":" + SoakScenario.ADMIN_PASS).getBytes(StandardCharsets.UTF_8));
    }

    private String orgOf(UUID keyId) throws Exception {
        try (Connection pg = SoakScenario.postgresConnection();
             PreparedStatement q = pg.prepareStatement("select org_id from api_keys where id = ?")) {
            q.setObject(1, keyId);
            try (ResultSet rs = q.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("the capped key has no organisation row");
                return rs.getString(1);
            }
        }
    }

    /** An organisation with no budget and a key with no budget: the class that must keep being served. */
    private Key issueUncappedKey() throws Exception {
        JsonNode org = SoakScenario.postJson(GATEWAY_A + "/admin/organizations", basicAuth(),
                Map.of("name", "fault-uncapped-" + System.currentTimeMillis()), 201);
        JsonNode key = SoakScenario.postJson(
                GATEWAY_A + "/admin/organizations/" + org.get("id").asText() + "/keys", basicAuth(),
                Map.of("label", "fault-uncapped", "kind", "service",
                        "rate_limit_rpm", 1_000_000, "rate_limit_tpm", 1_000_000_000), 201);
        return new Key(key.get("key").asText(), UUID.fromString(key.get("id").asText()));
    }

    /** The classes must be what the gates assume: capped has enforcing cost rules, uncapped has none. */
    private void assertClassesAreWhatTheySay() throws Exception {
        long cappedRules = costRules(capped.id());
        long uncappedRules = costRules(uncapped.id());
        log("cost rules: capped key %d, uncapped key %d".formatted(cappedRules, uncappedRules));
        if (cappedRules < 1) {
            throw new IllegalStateException("the capped key has no enforcing cost rule: the fault gates would prove nothing");
        }
        if (uncappedRules != 0) {
            throw new IllegalStateException("the 'uncapped' key has " + uncappedRules + " cost rule(s): issuing a key "
                    + "without a budget did not produce an uncapped identity, so that class cannot test fail-open");
        }
    }

    private long costRules(UUID keyId) throws Exception {
        try (Connection pg = SoakScenario.postgresConnection();
             PreparedStatement q = pg.prepareStatement("select count(*) from limit_rules where amount = 'COST' "
                     + "and action <> 'WARN' and applies_when::jsonb ->> 'credential' = ?")) {
            q.setString(1, keyId.toString());
            try (ResultSet rs = q.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    // ── the seeded ledger ───────────────────────────────────────────────────────

    /**
     * Rows in the CURRENT calendar month on the capped identity - the window a monthly cost rule sums. Written in
     * batches so a failure is visible early, and counted afterwards rather than assumed.
     */
    private void seedLedger() throws Exception {
        if (LEDGER_ROWS <= 0) {
            log("ledger seeding skipped (LEDGER_ROWS=0)");
            return;
        }
        long batch = 100_000;
        Instant start = Instant.now();
        try (Connection pg = SoakScenario.postgresConnection()) {
            pg.setAutoCommit(true);
            // trace_id carries an explicit seed marker. Review of 16 September: the reconciler had been calling a
            // row "seed" because it LACKED a request id, a status and an attempt - which is a description of
            // missing metadata, not provenance, and it quietly excluded a real unidentified charge. Seed rows are
            // now identified by what they carry, never by what they lack.
            try (PreparedStatement insert = pg.prepareStatement(
                    "insert into usage_events (org_id, api_key_id, model, provider, prompt_tokens, completion_tokens, "
                    + "total_tokens, cost_usd, cache_hit, created_at, origin, usage_provenance, trace_id) "
                    + "select ?::uuid, ?::uuid, 'gpt-load', 'openai', 25, 50, 75, 0.000035, false, "
                    + "date_trunc('month', now()) + random() * (now() - date_trunc('month', now())), "
                    + "'UPSTREAM', 'OBSERVED', '" + Reconciler.SEED_MARKER + "' from generate_series(1, ?)")) {
                for (long written = 0; written < LEDGER_ROWS; written += batch) {
                    insert.setString(1, cappedOrgId);
                    insert.setString(2, capped.id().toString());
                    insert.setLong(3, Math.min(batch, LEDGER_ROWS - written));
                    insert.executeUpdate();
                    if ((written / batch) % 10 == 0) {
                        log("seeding ledger: %d of %d rows".formatted(written + batch, LEDGER_ROWS));
                    }
                }
            }
            log("ledger seeded: %d rows in %ds; usage_events now holds %d rows for the capped key"
                    .formatted(LEDGER_ROWS, Duration.between(start, Instant.now()).toSeconds(), ledgerRows(capped.id())));

            // THE SEED BOUNDARY, captured now: seeding has completed and no traffic has started. Every row the run
            // writes afterwards gets a larger id, so `id > max_id_after_seed` separates run from seed exactly. A
            // created_at boundary taken at run START cannot do this - the seed spreads created_at up to the moment
            // each batch ran, which is after the run started - and that is how 462 seed rows once leaked into scope.
            try (PreparedStatement q = pg.prepareStatement(
                    "select count(*) filter (where trace_id = ?), coalesce(max(id), 0), clock_timestamp(), "
                    + "(select coalesce(max(id), 0) from provider_dispatches) from usage_events")) {
                q.setString(1, Reconciler.SEED_MARKER);
                try (ResultSet rs = q.executeQuery()) {
                    rs.next();
                    Path manifest = Path.of(SoakScenario.env("EVIDENCE", "out"), "seed-manifest.txt");
                    // Both populations get the SAME cut. A ledger scoped by id and dispatches scoped by an earlier
                    // run-start time would disagree about anything written between the two, and every such
                    // request would read as an attempt with no settlement.
                    writeSeedManifest(manifest, rs.getLong(1), rs.getLong(2), rs.getLong(4),
                            String.valueOf(rs.getTimestamp(3).toInstant()));
                    log("seed manifest: %d marked rows, ledger id boundary %d, dispatch id boundary %d -> %s"
                            .formatted(rs.getLong(1), rs.getLong(2), rs.getLong(4), manifest));
                }
            }
        }
    }

    /**
     * The seed's provenance, retained as evidence. A failure to write it fails the run immediately rather than after
     * eight minutes of load: without it the reconciler cannot attribute the seed, and will rightly refuse the run.
     */
    static void writeSeedManifest(Path file, long rows, long maxIdAfterSeed, long maxDispatchIdAfterSeed,
                                  String completedAt) throws java.io.IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Files.writeString(file, "marker=" + Reconciler.SEED_MARKER + "\nrows=" + rows + "\nmax_id_after_seed="
                + maxIdAfterSeed + "\nmax_dispatch_id_after_seed=" + maxDispatchIdAfterSeed
                + "\ncompleted_at=" + completedAt + "\n");
    }

    private long ledgerRows(UUID keyId) throws Exception {
        try (Connection pg = SoakScenario.postgresConnection();
             PreparedStatement q = pg.prepareStatement("select count(*) from usage_events where api_key_id = ?")) {
            q.setObject(1, keyId);
            try (ResultSet rs = q.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    // ── load ────────────────────────────────────────────────────────────────────

    static void readMarker() {
        try {
            String value = Files.exists(MARKER) ? Files.readString(MARKER).trim() : "none";
            String previous = markerNow.getAndSet(value);
            if (!previous.equals(value)) {
                log("marker: " + previous + " -> " + value);
                if ("removed".equals(value)) {
                    faultRemovedAtMillis.compareAndSet(0, System.currentTimeMillis());
                }
            }
        } catch (Exception ignored) {
            // an unreadable marker leaves the previous phase in place; the driver rewrites it every transition
        }
    }

    static Phase phase(long elapsedSeconds) {
        return phaseAt(elapsedSeconds, System.currentTimeMillis());
    }

    /**
     * The phase at one instant. A request is attributed to the phase in which it STARTED: the recovery gates judge
     * traffic that arrived after the settle allowance, and a request that arrived during the fault or the allowance is
     * not settled traffic because it happened to complete later. Attribution used to be taken at completion; over the
     * retained fault runs of 16 September that mislabelled 48-62 requests per failing run as settled (none of them
     * failed or ran over 5 s, so no verdict changed), and under a slower recovery it would decide one.
     */
    static Phase phaseAt(long elapsedSeconds, long atMillis) {
        String marker = markerNow.get();
        if ("active".equals(marker)) return Phase.FAULT;
        if ("removed".equals(marker)) {
            long removedAt = faultRemovedAtMillis.get();
            return removedAt != 0 && atMillis - removedAt > SETTLE_ALLOWANCE_MS
                    ? Phase.RECOVERY_SETTLED : Phase.RECOVERY_SETTLING;
        }
        return elapsedSeconds < WARMUP_SECONDS ? Phase.WARMUP : Phase.STEADY;
    }

    static void fire(long n) {
        Class_ klass = (n % 2 == 0) ? Class_.CAPPED : Class_.UNCAPPED;
        Key key = klass == Class_.CAPPED ? capped : uncapped;
        String body;
        try {
            body = SoakScenario.JSON.writeValueAsString(Map.of(
                    "model", "gpt-load", "temperature", 0.0,
                    "messages", List.of(Map.of("role", "user", "content", SoakScenario.randomPrompt(n)))));
        } catch (Exception impossible) {
            throw new RuntimeException(impossible);
        }
        String replica = (n % 4 < 2) ? "A" : "B";
        String target = ("A".equals(replica) ? GATEWAY_A : GATEWAY_B) + "/v1/chat/completions";
        // THE JOIN KEY, supplied by the client. RequestCorrelationFilter accepts an inbound X-Request-ID within
        // [A-Za-z0-9._-]{1,128}, stores it as client_request_id on the ledger row, and echoes it back. That is the
        // whole correlation chain, already built: this id -> usage_events.client_request_id -> request_id ->
        // attempt_id, which IS provider_dispatches.dispatch_id (ModelRouter mints one UUID for both). No new
        // identity scheme is introduced here, because introducing one would only invite the two to disagree.
        String clientRequestId = clientRequestId(klass, replica, n);
        HttpRequest request = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Request-ID", clientRequestId)
                .header("Authorization", "Bearer " + key.value())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        inFlight.incrementAndGet();
        long start = System.nanoTime();
        long startedAt = System.currentTimeMillis();
        Phase phase = phase((startedAt - startedAtMillis) / 1000);   // attributed where the request STARTED
        int status = -1;
        String code = "(none)";
        String echoed = "";
        try {
            HttpResponse<String> response = SoakScenario.HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            status = response.statusCode();
            echoed = response.headers().firstValue("X-Request-ID").orElse("");
            if (status < 200 || status >= 300) {
                code = errorCode(response.body());
            }
        } catch (Exception e) {
            code = e.getClass().getSimpleName();
        } finally {
            long millis = (System.nanoTime() - start) / 1_000_000;
            record(phase, klass, replica, status, code, millis);
            // The CLIENT's own account of what it asked for and what it observed, written per request rather
            // than aggregated into a counter. Without this there is nothing on the client side to join a ledger
            // row to, which is why the +178 and the 252 could never be resolved from the retained evidence.
            // http_status is -1 when the request never received one at all: the client gave up, or the
            // connection failed. echoed_id is the gateway's confirmation that it saw the same id we sent.
            clientOutcomes.add("%s,%s,%s,%s,%d,%d,%d,%s,%s".formatted(
                    clientRequestId, phase, klass, replica, startedAt, millis, status,
                    code.replace(',', ';'), echoed.equals(clientRequestId) ? "yes" : "no"));
            inFlight.decrementAndGet();
        }
    }

    /** One line per request: the client's observed outcome, keyed by the id the gateway echoes back. */
    static final java.util.Queue<String> clientOutcomes = new java.util.concurrent.ConcurrentLinkedQueue<>();
    static final String CLIENT_OUTCOME_HEADER =
            "client_request_id,phase,class,replica,started_at_ms,latency_ms,http_status,error_code,id_echoed";

    /**
     * The join key the client sends and the gateway echoes. Kept as a named function, not an inline format
     * string, so a test can assert the shape the correlation filter must accept: RequestCorrelationFilter
     * silently REGENERATES any inbound id outside [A-Za-z0-9._-]{1,128}, which would replace our key with a
     * random UUID, break the echo, and leave client_request_id holding an id the harness never recorded.
     */
    static String clientRequestId(Class_ klass, String replica, long n) {
        return "ltc-%s-%s-%d".formatted(klass == Class_.CAPPED ? "cap" : "unc", replica, n);
    }

    /** Written to the evidence directory so the reconciliation has both sides of the join. */
    static void writeClientOutcomes() {
        writeClientOutcomes(Path.of(SoakScenario.env("EVIDENCE", "out"), "client-outcomes.csv"));
    }

    /** The writer itself, taking its target, so a test drives this code rather than a copy of it. */
    static void writeClientOutcomes(Path out) {
        try {
            if (out.getParent() != null) Files.createDirectories(out.getParent());
            try (java.io.BufferedWriter w = Files.newBufferedWriter(out)) {
                w.write(CLIENT_OUTCOME_HEADER);
                w.newLine();
                for (String line : clientOutcomes) {
                    w.write(line);
                    w.newLine();
                }
            }
            log("client outcomes written: %d rows -> %s".formatted(clientOutcomes.size(), out));
        } catch (Exception e) {
            // A retention failure must be VISIBLE. Losing the client side of the join silently is how the last
            // investigation ended with nothing to join against.
            log("CLIENT OUTCOME RETENTION FAILED: " + e);
        }
    }

    static String errorCode(String body) {
        if (body == null) return "(empty)";
        String text = body.strip();
        // A refused STREAM answers with its error as one SSE event (`data:{"error":...}`), not a bare JSON body.
        if (text.startsWith("data:")) {
            int end = text.indexOf('\n');
            text = (end < 0 ? text.substring(5) : text.substring(5, end)).strip();
        }
        try {
            JsonNode error = SoakScenario.JSON.readTree(text).get("error");
            if (error != null && error.get("code") != null) return error.get("code").asText();
        } catch (Exception notJson) {
            // fall through: the body is the evidence either way
        }
        return "(unparsed)";
    }

    static String bucket(Phase phase, Class_ klass) {
        return phase + ":" + klass;
    }

    static void record(Phase phase, Class_ klass, String replica, int status, String code, long millis) {
        String bucket = bucket(phase, klass);
        tally(bucket, status, code, millis);
        // AND per replica, so settled success and latency can be REQUIRED OF EACH GATEWAY rather than of the
        // estate's average. One replica serving perfectly hides the other refusing everything - which is the
        // state both gateways were actually in on 16 September, while the estate-wide gate saw only a class.
        tally(bucket + ":" + replica, status, code, millis);
        if (status >= 200 && status < 300) {
            clientSuccesses.incrementAndGet();
            if (klass == Class_.CAPPED && (phase == Phase.RECOVERY_SETTLING || phase == Phase.RECOVERY_SETTLED)) {
                long at = System.currentTimeMillis();
                firstCappedSuccessAfterRecovery.compareAndSet(0, at);
                firstCappedSuccessByReplica.computeIfAbsent(replica, k -> new AtomicLong()).compareAndSet(0, at);
            }
        }
    }

    /** Statuses, refusal codes and latency for ONE bucket. Called for the class bucket and its replica twin. */
    private static void tally(String bucket, int status, String code, long millis) {
        statuses.computeIfAbsent(bucket, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(status, k -> new AtomicLong()).incrementAndGet();
        if (status < 200 || status >= 300) {
            codes.computeIfAbsent(bucket, k -> new ConcurrentHashMap<>())
                    .computeIfAbsent(code, k -> new AtomicLong()).incrementAndGet();
        }
        Histogram histogram = latencies.computeIfAbsent(bucket,
                k -> new Histogram(Duration.ofMinutes(2).toMillis(), 3));
        synchronized (histogram) {
            histogram.recordValue(Math.min(millis, histogram.getHighestTrackableValue()));
        }
    }

    private static void quiesce() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000;
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
    }

    // ── the verdict ─────────────────────────────────────────────────────────────

    static long total(String bucket) {
        ConcurrentHashMap<Integer, AtomicLong> byStatus = statuses.get(bucket);
        return byStatus == null ? 0 : byStatus.values().stream().mapToLong(AtomicLong::get).sum();
    }

    static long withStatus(String bucket, int status) {
        ConcurrentHashMap<Integer, AtomicLong> byStatus = statuses.get(bucket);
        if (byStatus == null) return 0;
        AtomicLong count = byStatus.get(status);
        return count == null ? 0 : count.get();
    }

    static long success(String bucket) {
        ConcurrentHashMap<Integer, AtomicLong> byStatus = statuses.get(bucket);
        if (byStatus == null) return 0;
        return byStatus.entrySet().stream().filter(e -> e.getKey() >= 200 && e.getKey() < 300)
                .mapToLong(e -> e.getValue().get()).sum();
    }

    static long withCode(String bucket, String code) {
        ConcurrentHashMap<String, AtomicLong> byCode = codes.get(bucket);
        if (byCode == null) return 0;
        AtomicLong count = byCode.get(code);
        return count == null ? 0 : count.get();
    }

    static long percentile(String bucket, double percentile) {
        Histogram histogram = latencies.get(bucket);
        if (histogram == null) return 0;
        synchronized (histogram) {
            return histogram.getValueAtPercentile(percentile);
        }
    }

    static long p99(String bucket) {
        return percentile(bucket, 99.0);
    }

    /**
     * EVERY gate, each stated as what the fault REQUIRES rather than as "no errors". Empty = all passed.
     *
     * <p>COLLECTED, not returned one at a time. A run that fails three ways used to report the first and hide the
     * other two, so each re-run revealed one more problem instead of the whole picture - and the 16 September
     * latency run reported only "the capped class never recovered" while BOTH gateways were in fact refusing all
     * traffic, capped and uncapped, at the auth filter.
     */
    static List<String> faultProblems(long recoveryMillis) {
        List<String> problems = new java.util.ArrayList<>();
        long cappedFaultTotal = total(bucket(Phase.FAULT, Class_.CAPPED));
        long cappedFaultSuccess = success(bucket(Phase.FAULT, Class_.CAPPED));
        long cappedRefusedWithCode = withCode(bucket(Phase.FAULT, Class_.CAPPED), EXPECTED_CODE);
        long cappedFaultP99 = p99(bucket(Phase.FAULT, Class_.CAPPED));

        if (cappedFaultTotal == 0) {
            problems.add("no capped request completed while the fault was active");
        } else if ("refused-503".equals(CAPPED_UNDER_FAULT)) {
            if (cappedRefusedWithCode < Math.ceil(cappedFaultTotal * MIN_SUCCESS)) {
                problems.add("capped traffic under the fault: %d of %d carried %s (need %.0f%%)"
                        .formatted(cappedRefusedWithCode, cappedFaultTotal, EXPECTED_CODE, MIN_SUCCESS * 100));
            }
            if (cappedFaultP99 > REFUSAL_P99_MS) {
                problems.add("refusals were not bounded: capped p99 %d ms under the fault (limit %d ms)"
                        .formatted(cappedFaultP99, REFUSAL_P99_MS));
            }
        } else if (cappedFaultSuccess < Math.ceil(cappedFaultTotal * MIN_SUCCESS)) {
            // served: a fault in a tier the request path can do without (the cache) must not refuse the capped
            // class either - otherwise "the cache steps aside" would be asserted of the uncapped class alone.
            problems.add("capped traffic must be served through this fault: %d of %d were 2xx (need %.0f%%)"
                    .formatted(cappedFaultSuccess, cappedFaultTotal, MIN_SUCCESS * 100));
        }

        long uncappedFaultTotal = total(bucket(Phase.FAULT, Class_.UNCAPPED));
        long uncappedFaultSuccess = success(bucket(Phase.FAULT, Class_.UNCAPPED));
        if (uncappedFaultTotal == 0) {
            problems.add("no uncapped request completed while the fault was active");
        } else if (uncappedFaultSuccess < Math.ceil(uncappedFaultTotal * MIN_SUCCESS)) {
            problems.add("uncapped traffic must be served through the fault: %d of %d were 2xx (need %.0f%%)"
                    .formatted(uncappedFaultSuccess, uncappedFaultTotal, MIN_SUCCESS * 100));
        }

        if (recoveryMillis < 0) {
            problems.add("the capped class never recovered after the fault was removed");
        } else if (recoveryMillis > RECOVERY_WITHIN_MS) {
            problems.add("recovery took %d ms after the fault was removed (limit %d ms)"
                    .formatted(recoveryMillis, RECOVERY_WITHIN_MS));
        }

        // PER REPLICA: the estate-wide first success above can be satisfied by ONE gateway while the other is
        // still refusing everything, so recovery is established for each replica or not at all.
        long removedAt = faultRemovedAtMillis.get();
        for (String replica : List.of("A", "B")) {
            AtomicLong first = firstCappedSuccessByReplica.get(replica);
            if (removedAt == 0 || first == null || first.get() == 0) {
                problems.add("gateway " + replica + " never served a capped request after the fault was removed");
            } else if (first.get() - removedAt > RECOVERY_WITHIN_MS) {
                problems.add("gateway %s recovered in %d ms (limit %d ms)"
                        .formatted(replica, first.get() - removedAt, RECOVERY_WITHIN_MS));
            }
        }

        // SETTLED, for BOTH classes and on latency as well as success. The uncapped class was previously examined
        // only during the fault, so an estate that came back serving budgets while everything else timed out -
        // or came back slow - would still have read as recovered.
        for (Class_ klass : Class_.values()) {
            String settled = bucket(Phase.RECOVERY_SETTLED, klass);
            long settledTotal = total(settled);
            if (settledTotal == 0) {
                problems.add("no %s request completed after the settle allowance: recovery was not observed long enough"
                        .formatted(klass));
                continue;
            }
            if (success(settled) < Math.ceil(settledTotal * MIN_SUCCESS)) {
                problems.add("%s traffic did not settle: %d of %d were 2xx more than %d ms after removal (need %.0f%%)"
                        .formatted(klass, success(settled), settledTotal, SETTLE_ALLOWANCE_MS, MIN_SUCCESS * 100));
            }
            if (p99(settled) > SETTLED_P99_MS) {
                problems.add("%s latency did not settle: p99 %d ms after recovery (limit %d ms)"
                        .formatted(klass, p99(settled), SETTLED_P99_MS));
            }
            // PER REPLICA too. The estate-wide figures above are satisfied by a healthy average; these are not.
            for (String replica : List.of("A", "B")) {
                String perReplica = settled + ":" + replica;
                long replicaTotal = total(perReplica);
                if (replicaTotal == 0) {
                    problems.add("gateway %s completed no %s request after the settle allowance".formatted(replica, klass));
                    continue;
                }
                if (success(perReplica) < Math.ceil(replicaTotal * MIN_SUCCESS)) {
                    problems.add("gateway %s did not settle for %s: %d of %d were 2xx (need %.0f%%)"
                            .formatted(replica, klass, success(perReplica), replicaTotal, MIN_SUCCESS * 100));
                }
                if (p99(perReplica) > SETTLED_P99_MS) {
                    problems.add("gateway %s latency did not settle for %s: p99 %d ms (limit %d ms)"
                            .formatted(replica, klass, p99(perReplica), SETTLED_P99_MS));
                }
            }
        }
        return problems;
    }

    private boolean report() throws Exception {
        // FIRST, before any gate can return early. The client side of the correlation join is worthless if it is
        // only written on the happy path: a failing run is exactly the one whose evidence gets examined.
        writeClientOutcomes();
        for (Phase phase : Phase.values()) {
            for (Class_ klass : Class_.values()) {
                String bucket = bucket(phase, klass);
                if (total(bucket) == 0) continue;
                log("%-16s completed=%d 2xx=%d statuses=%s codes=%s p50=%dms p99=%dms".formatted(bucket, total(bucket),
                        success(bucket), statuses.get(bucket), codes.getOrDefault(bucket, new ConcurrentHashMap<>()),
                        percentile(bucket, 50.0), p99(bucket)));
            }
        }
        long warmupCapped = total(bucket(Phase.WARMUP, Class_.CAPPED));
        long warmupCappedOk = success(bucket(Phase.WARMUP, Class_.CAPPED));
        long warmupUncapped = total(bucket(Phase.WARMUP, Class_.UNCAPPED));
        long warmupUncappedOk = success(bucket(Phase.WARMUP, Class_.UNCAPPED));
        String warmupProblem = null;
        if (warmupCapped == 0 || warmupUncapped == 0) {
            warmupProblem = "a traffic class sent nothing during warmup";
        } else if (warmupCappedOk < Math.ceil(warmupCapped * MIN_SUCCESS)
                || warmupUncappedOk < Math.ceil(warmupUncapped * MIN_SUCCESS)) {
            warmupProblem = "warmup unsuccessful: capped %d/%d, uncapped %d/%d were 2xx (need %.0f%%)"
                    .formatted(warmupCappedOk, warmupCapped, warmupUncappedOk, warmupUncapped, MIN_SUCCESS * 100);
        }
        long removedAt = faultRemovedAtMillis.get();
        long firstOk = firstCappedSuccessAfterRecovery.get();
        long recoveryMillis = removedAt == 0 ? -1 : (firstOk == 0 ? -1 : firstOk - removedAt);
        List<String> problems = new java.util.ArrayList<>();
        if (warmupProblem != null) {
            problems.add(warmupProblem);
        }
        problems.addAll(faultProblems(recoveryMillis));

        // THE LEDGER, BOTH DIRECTIONS AND PER CLASS. Missing rows are spend that was served and never recorded.
        // A SURPLUS is not automatically wrong - a request the client abandoned at its 30 s timeout may still have
        // been served and billed - but it is explicable only up to the number of requests that actually aborted.
        // The previous assertion accepted any surplus, so it could not tell exactly-once from double billing.
        // This bounds it; identifier-level reconciliation needs the harness to echo a request id and match it
        // back, which is a larger change and is not claimed here.
        Thread.sleep(5_000);   // let the journal's replay deliver what the last requests wrote
        long cappedRows = ledgerSuccessRows(capped.id());
        long uncappedRows = ledgerSuccessRows(uncapped.id());
        // PER CLASS, not summed. The previous version read each class separately and then ADDED them before
        // comparing against global totals, so ten rows missing on the capped identity and ten extra on the
        // uncapped one cancelled out and passed - the comment said "per class" while the arithmetic did not.
        reconcile("capped", cappedRows, classSuccesses(Class_.CAPPED), classAborted(Class_.CAPPED), problems);
        reconcile("uncapped", uncappedRows, classSuccesses(Class_.UNCAPPED), classAborted(Class_.UNCAPPED), problems);
        long ledgerServed = cappedRows + uncappedRows;
        long clientOk = clientSuccesses.get();
        long aborted = aborted();

        log(("FAULT RESULT fault=%s refusals_bounded_p99=%dms recovery_ms=%s recovery_by_replica=%s "
                + "ledger_rows_for_2xx=%d/%d (capped %d, uncapped %d) aborted=%d")
                .formatted(SoakScenario.env("FAULT", "(unset)"), p99(bucket(Phase.FAULT, Class_.CAPPED)),
                        recoveryMillis < 0 ? "never" : String.valueOf(recoveryMillis), recoveryByReplica(removedAt),
                        ledgerServed, clientOk, cappedRows, uncappedRows, aborted));
        if (!problems.isEmpty()) {
            for (String problem : problems) {
                log("GATE FAILED: " + problem);
            }
            log("VERDICT: FAIL (%d gate(s) failed; first: %s)".formatted(problems.size(), problems.get(0)));
            return false;
        }
        log("VERDICT: PASS");
        return true;
    }

    /**
     * One class's ledger rows against ITS OWN client successes and ITS OWN ambiguous outcomes. Missing rows are
     * spend served and never recorded. A surplus is explicable only up to the number of that class's requests
     * that actually aborted - a request abandoned at the client's 30s timeout may still have been served and
     * billed. This BOUNDS the surplus; it is not identifier-level exactly-once, which needs the harness to echo
     * a request id and match it back, and is not claimed here.
     */
    private static void reconcile(String klass, long rows, long clientOk, long aborted, List<String> problems) {
        if (rows < clientOk) {
            problems.add("%s: the ledger is MISSING rows - %d successful rows for %d client 2xx"
                    .formatted(klass, rows, clientOk));
        } else if (rows - clientOk > aborted) {
            problems.add(("%s: the ledger holds %d rows the clients cannot account for - %d rows for %d client "
                    + "2xx, with only %d aborted requests to explain a surplus")
                    .formatted(klass, rows - clientOk, rows, clientOk, aborted));
        }
    }

    private static long classSuccesses(Class_ klass) {
        long total = 0;
        for (Phase phase : Phase.values()) {
            total += success(bucket(phase, klass));
        }
        return total;
    }

    private static long classAborted(Class_ klass) {
        long total = 0;
        for (Phase phase : Phase.values()) {
            total += withStatus(bucket(phase, klass), -1);
        }
        return total;
    }

    /** Requests that never received a status at all - the only honest explanation for a ledger row with no 2xx. */
    private static long aborted() {
        long total = 0;
        for (Phase phase : Phase.values()) {
            for (Class_ klass : Class_.values()) {
                total += withStatus(bucket(phase, klass), -1);
            }
        }
        return total;
    }

    private static String recoveryByReplica(long removedAt) {
        StringBuilder out = new StringBuilder();
        for (String replica : List.of("A", "B")) {
            AtomicLong first = firstCappedSuccessByReplica.get(replica);
            out.append(replica).append('=')
                    .append(removedAt == 0 || first == null || first.get() == 0
                            ? "never" : String.valueOf(first.get() - removedAt))
                    .append(' ');
        }
        return out.toString().trim();
    }

    /** Rows the gateway wrote for served requests (the seeded rows are 0.000035 each and pre-date the load). */
    private long ledgerSuccessRows(UUID keyId) throws Exception {
        try (Connection pg = SoakScenario.postgresConnection();
             PreparedStatement q = pg.prepareStatement("select count(*) from usage_events where api_key_id = ? "
                     + "and status = 200 and created_at > ?")) {
            q.setObject(1, keyId);
            q.setObject(2, java.sql.Timestamp.from(Instant.ofEpochMilli(startedAtMillis)));
            try (ResultSet rs = q.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    static void log(String message) {
        System.out.println("[fault " + Instant.now() + "] " + message);
    }

    private FaultScenario() { }
}
