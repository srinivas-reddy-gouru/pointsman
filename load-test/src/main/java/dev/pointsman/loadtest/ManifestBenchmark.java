package dev.pointsman.loadtest;

import org.HdrHistogram.Histogram;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SLICE S1 / UNKNOWN U1 of the reconcile recovery design: the cost of the SYNCHRONOUS reservation manifest on the
 * request path, measured as the representative transactions at the qualified rate against the soak's own
 * PostgreSQL, with the intended tables and indexes, durability as shipped (synchronous_commit on), and the table
 * growth of a long run. Per simulated request, in order:
 *   PREPARE  one transaction: read the tag's durable watermark, insert CAPS counter_reservation rows PREPARED
 *            (budget-recovery.md 4.2, D1: durable before any Redis effect);
 *   (the request is served: REQUEST_MS of simulated dispatch)
 *   SETTLE   one transaction: SELECT ... FOR SHARE on budget_trust, insert CAPS usage_charges rows with the next
 *            evidence sequence, transition the reservations to SETTLED with apply_state OWED (4.2's atomic settlement);
 *   ACK      one small transaction: apply_state APPLIED (what the caller records after the Redis apply).
 * What this measures: the database-side latency of each transaction under the mixed profile's concurrent load, the
 * pool wait, throughput held, and table/index growth. What it does NOT measure: the request-path latency with the
 * write in line - that needs the write inside the gateway (slice S2 behind a flag), and the driver script records
 * request latency of the mixed profile with and without this load on the same database as the nearest evidence.
 *
 * Commands: {@code seed <rows>} (representative growth through COPY), {@code load} (the measured run).
 * Environment: PG_URL/PG_USER/PG_PASSWORD (the soak's Postgres), RPS (200), MINUTES (10), CAPS (2), REQUEST_MS (260),
 * POOL (20, the gateway's Hikari maximum), OUT (report directory), TAG (the budget_trust tag to lock; created if absent).
 */
public final class ManifestBenchmark {

    static final String PG_URL = SoakScenario.env("PG_URL", "jdbc:postgresql://localhost:5434/pointsman");
    static final String PG_USER = SoakScenario.env("PG_USER", "postgres");
    static final String PG_PASSWORD = SoakScenario.env("PG_PASSWORD", "postgres");
    static final int RPS = Integer.parseInt(SoakScenario.env("RPS", "200"));
    static final int MINUTES = Integer.parseInt(SoakScenario.env("MINUTES", "10"));
    static final int CAPS = Integer.parseInt(SoakScenario.env("CAPS", "2"));
    static final long REQUEST_MS = Long.parseLong(SoakScenario.env("REQUEST_MS", "260"));
    static final int POOL = Integer.parseInt(SoakScenario.env("POOL", "20"));
    static final Path OUT = Path.of(SoakScenario.env("OUT", "manifest-benchmark"));
    static final String TAG = SoakScenario.env("TAG", "manifest-benchmark");

    static final String[] COUNTERS = {
            "{" + TAG + "}:limitrule:" + UUID.nameUUIDFromBytes("key".getBytes()) + ":credential=k:2026-09",
            "{" + TAG + "}:limitrule:" + UUID.nameUUIDFromBytes("org".getBytes()) + ":org=o:2026-09",
            "{" + TAG + "}:limitrule:" + UUID.nameUUIDFromBytes("platform".getBytes()) + ":platform:2026-09"};

    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException("usage: seed <rows> | load");
        Files.createDirectories(OUT);
        try (Connection c = connect()) {
            schema(c);
        }
        switch (args[0]) {
            case "seed" -> seed(Long.parseLong(args[1]));
            case "load" -> load();
            default -> throw new IllegalArgumentException("usage: seed <rows> | load");
        }
    }

    static Connection connect() throws SQLException {
        return DriverManager.getConnection(PG_URL, PG_USER, PG_PASSWORD);
    }

    /** The intended shape of budget-recovery.md 4.2 and 4.3, with the indexes recovery and settlement need. */
    static void schema(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("create table if not exists counter_reservation ("
                    + "counter_reservation_id uuid primary key, request_id uuid not null, instance_id text not null,"
                    + " generation bigint not null, counter_key text not null, rule_id uuid not null, bucket_id text not null,"
                    + " period_start timestamptz not null, period_end timestamptz not null,"
                    + " reserved_micros bigint not null, upper_bound_micros bigint not null, state text not null,"
                    + " settled_micros bigint, evidence_seq bigint, apply_state text, apply_status text,"
                    + " created_at timestamptz not null default now(), updated_at timestamptz not null default now())");
            s.execute("create index if not exists idx_cr_request on counter_reservation(request_id)");
            s.execute("create index if not exists idx_cr_counter_state on counter_reservation(counter_key, bucket_id, state)");
            s.execute("create index if not exists idx_cr_evidence_seq on counter_reservation(evidence_seq)");
            s.execute("create sequence if not exists evidence_seq_seq");
            s.execute("create table if not exists usage_charges (event_id uuid not null, counter_reservation_id uuid not null,"
                    + " counter_key text not null, rule_id uuid not null, bucket_id text not null, micros bigint not null,"
                    + " generation bigint not null, evidence_seq bigint not null, primary key (event_id, counter_reservation_id))");
            s.execute("create index if not exists idx_uc_counter on usage_charges(counter_key, bucket_id, evidence_seq)");
            // The trust row the settlement takes FOR SHARE (4.2 step 1); the gateway's migration owns the table.
            try (ResultSet rs = s.executeQuery("select 1 from budget_trust where tag = '" + TAG + "'")) {
                if (!rs.next()) {
                    s.execute("insert into budget_trust (tag, generation, state, max_durable_seq, trusted_at) values ('" + TAG + "', 1, 'TRUSTED', 0, now())");
                }
            }
        }
    }

    /** Representative growth: {@code rows} settled reservations with their charges, through COPY. */
    static void seed(long rows) throws Exception {
        long t0 = System.nanoTime();
        try (Connection c = connect()) {
            c.setAutoCommit(false);
            CopyManager copy = c.unwrap(PGConnection.class).getCopyAPI();
            long done = 0;
            while (done < rows) {
                StringBuilder res = new StringBuilder(1 << 20), chg = new StringBuilder(1 << 20);
                long batch = Math.min(50_000, rows - done);
                for (int i = 0; i < batch; i++) {
                    UUID id = UUID.randomUUID(), req = UUID.randomUUID(), event = UUID.randomUUID();
                    String counter = COUNTERS[i % CAPS];
                    long seq = done + i + 1;
                    res.append(id).append('\t').append(req).append("\tseed\t1\t").append(counter).append('\t')
                            .append(UUID.nameUUIDFromBytes(counter.getBytes())).append("\t2026-09\t2026-09-01T00:00:00Z\t2026-10-01T00:00:00Z\t")
                            .append("1000000\t1400000\tSETTLED\t35\t").append(seq).append("\tAPPLIED\tapplied\tnow()\tnow()\n");
                    chg.append(event).append('\t').append(id).append('\t').append(counter).append('\t')
                            .append(UUID.nameUUIDFromBytes(counter.getBytes())).append("\t2026-09\t35\t1\t").append(seq).append('\n');
                }
                copy.copyIn("copy counter_reservation (counter_reservation_id, request_id, instance_id, generation, counter_key, rule_id,"
                        + " bucket_id, period_start, period_end, reserved_micros, upper_bound_micros, state, settled_micros, evidence_seq,"
                        + " apply_state, apply_status, created_at, updated_at) from stdin", new StringReader(res.toString().replace("now()", Instant.now().toString())));
                copy.copyIn("copy usage_charges (event_id, counter_reservation_id, counter_key, rule_id, bucket_id, micros, generation, evidence_seq) from stdin",
                        new StringReader(chg.toString()));
                c.commit();
                done += batch;
                if (done % 500_000 == 0) System.out.printf("[seed] %,d rows%n", done);
            }
            try (Statement s = c.createStatement()) {
                s.execute("select setval('evidence_seq_seq', " + (rows + 1) + ")");
                s.execute("analyze counter_reservation");
                s.execute("analyze usage_charges");
            }
            c.commit();
        }
        report("seed", "seeded %,d reservations and charges in %.1f s; %s".formatted(rows, (System.nanoTime() - t0) / 1e9, sizes()));
    }

    static String sizes() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select relname, pg_size_pretty(pg_total_relation_size(oid)), pg_total_relation_size(oid) from pg_class "
                     + "where relname in ('counter_reservation','usage_charges') order by relname")) {
            StringBuilder b = new StringBuilder();
            while (rs.next()) b.append(rs.getString(1)).append('=').append(rs.getString(2)).append(" (").append(rs.getLong(3)).append(" B) ");
            return b.toString().trim();
        }
    }

    static long xactCommits() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select xact_commit from pg_stat_database where datname = current_database()")) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }

    static final class Pool {
        final BlockingQueue<Connection> free = new ArrayBlockingQueue<>(POOL);
        final Histogram wait = new Histogram(3_600_000_000L, 3);

        Pool() throws SQLException {
            for (int i = 0; i < POOL; i++) {
                Connection c = connect();
                c.setAutoCommit(false);
                free.add(c);
            }
        }

        Connection take() throws InterruptedException {
            long t = System.nanoTime();
            Connection c = free.take();
            synchronized (wait) { wait.recordValue(Math.max(1, (System.nanoTime() - t) / 1_000)); }
            return c;
        }

        void give(Connection c) {
            free.add(c);
        }
    }

    static final Histogram PREPARE = new Histogram(3_600_000_000L, 3), SETTLE = new Histogram(3_600_000_000L, 3), ACK = new Histogram(3_600_000_000L, 3);
    static final AtomicLong scheduled = new AtomicLong(), completed = new AtomicLong(), failed = new AtomicLong();

    static void load() throws Exception {
        Pool pool = new Pool();
        long total = (long) RPS * MINUTES * 60;
        long intervalNs = 1_000_000_000L / RPS;
        String sizesBefore = sizes();
        long commitsBefore = xactCommits();
        report("load", "start %s: %d rps x %d min = %,d requests, %d caps, request %d ms, pool %d; before: %s".formatted(
                Instant.now(), RPS, MINUTES, total, CAPS, REQUEST_MS, POOL, sizesBefore));
        CountDownLatch done = new CountDownLatch((int) total);
        long start = System.nanoTime();
        try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (long i = 0; i < total; i++) {
                long due = start + i * intervalNs;
                long sleep = due - System.nanoTime();
                if (sleep > 0) TimeUnit.NANOSECONDS.sleep(sleep);
                scheduled.incrementAndGet();
                threads.submit(() -> {
                    try {
                        request(pool);
                        completed.incrementAndGet();
                    } catch (Exception e) {
                        failed.incrementAndGet();
                        if (failed.get() <= 5) System.err.println("[load] request failed: " + e);
                    } finally {
                        done.countDown();
                    }
                });
                if (i % (RPS * 60L) == 0 && i > 0) {
                    report("load", "%d min: scheduled %,d completed %,d failed %,d; prepare p99 %.2f ms settle p99 %.2f ms".formatted(
                            i / (RPS * 60L), scheduled.get(), completed.get(), failed.get(), p(PREPARE, 99), p(SETTLE, 99)));
                }
            }
            done.await(5, TimeUnit.MINUTES);
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        long commitsAfter = xactCommits();
        String sizesAfter = sizes();
        report("load", "END %s: %,d scheduled, %,d completed, %,d failed in %.1f s (%.1f req/s held); commits %,d".formatted(
                Instant.now(), scheduled.get(), completed.get(), failed.get(), seconds, completed.get() / seconds, commitsAfter - commitsBefore));
        report("load", "PREPARE tx (ms): " + summary(PREPARE));
        report("load", "SETTLE  tx (ms): " + summary(SETTLE));
        report("load", "ACK     tx (ms): " + summary(ACK));
        report("load", "pool wait (ms): " + summary(pool.wait));
        report("load", "sizes before: " + sizesBefore);
        report("load", "sizes after:  " + sizesAfter);
        report("load", "request-path estimate (serial, added to a request): prepare p50+settle p50+ack p50 = %.2f ms; p99 sum = %.2f ms - an ESTIMATE of the in-line cost, not a measurement of it (S2)".formatted(
                p(PREPARE, 50) + p(SETTLE, 50) + p(ACK, 50), p(PREPARE, 99) + p(SETTLE, 99) + p(ACK, 99)));
    }

    static void request(Pool pool) throws Exception {
        UUID request = UUID.randomUUID();
        List<UUID> reservations = new ArrayList<>(CAPS);
        for (int i = 0; i < CAPS; i++) reservations.add(UUID.randomUUID());
        // PREPARE
        long t = System.nanoTime();
        Connection c = pool.take();
        try {
            try (PreparedStatement wm = c.prepareStatement("select max_durable_seq from budget_trust where tag = ?")) {
                wm.setString(1, TAG);
                try (ResultSet rs = wm.executeQuery()) { rs.next(); }
            }
            try (PreparedStatement ins = c.prepareStatement("insert into counter_reservation (counter_reservation_id, request_id, instance_id,"
                    + " generation, counter_key, rule_id, bucket_id, period_start, period_end, reserved_micros, upper_bound_micros, state)"
                    + " values (?, ?, 'bench', 1, ?, ?, '2026-09', '2026-09-01T00:00:00Z', '2026-10-01T00:00:00Z', 1000000, 1400000, 'PREPARED')")) {
                for (int i = 0; i < CAPS; i++) {
                    ins.setObject(1, reservations.get(i));
                    ins.setObject(2, request);
                    ins.setString(3, COUNTERS[i]);
                    ins.setObject(4, UUID.nameUUIDFromBytes(COUNTERS[i].getBytes()));
                    ins.addBatch();
                }
                ins.executeBatch();
            }
            c.commit();
        } catch (Exception e) {
            c.rollback();
            throw e;
        } finally {
            pool.give(c);
        }
        synchronized (PREPARE) { PREPARE.recordValue(Math.max(1, (System.nanoTime() - t) / 1_000)); }
        // the request is served
        Thread.sleep(REQUEST_MS);
        // SETTLE
        t = System.nanoTime();
        c = pool.take();
        try {
            try (PreparedStatement lock = c.prepareStatement("select generation from budget_trust where tag = ? for share")) {
                lock.setString(1, TAG);
                try (ResultSet rs = lock.executeQuery()) { rs.next(); }
            }
            UUID event = UUID.randomUUID();
            try (PreparedStatement chg = c.prepareStatement("insert into usage_charges (event_id, counter_reservation_id, counter_key, rule_id,"
                    + " bucket_id, micros, generation, evidence_seq) values (?, ?, ?, ?, '2026-09', 35, 1, nextval('evidence_seq_seq'))");
                 PreparedStatement upd = c.prepareStatement("update counter_reservation set state = 'SETTLED', settled_micros = 35,"
                    + " evidence_seq = currval('evidence_seq_seq'), apply_state = 'OWED', updated_at = now() where counter_reservation_id = ?")) {
                for (int i = 0; i < CAPS; i++) {
                    chg.setObject(1, event);
                    chg.setObject(2, reservations.get(i));
                    chg.setString(3, COUNTERS[i]);
                    chg.setObject(4, UUID.nameUUIDFromBytes(COUNTERS[i].getBytes()));
                    chg.addBatch();
                    upd.setObject(1, reservations.get(i));
                    upd.addBatch();
                }
                chg.executeBatch();
                upd.executeBatch();
            }
            c.commit();
        } catch (Exception e) {
            c.rollback();
            throw e;
        } finally {
            pool.give(c);
        }
        synchronized (SETTLE) { SETTLE.recordValue(Math.max(1, (System.nanoTime() - t) / 1_000)); }
        // ACK (after the Redis apply)
        t = System.nanoTime();
        c = pool.take();
        try {
            try (PreparedStatement ack = c.prepareStatement("update counter_reservation set apply_state = 'APPLIED', apply_status = 'applied',"
                    + " updated_at = now() where counter_reservation_id = ?")) {
                for (UUID r : reservations) {
                    ack.setObject(1, r);
                    ack.addBatch();
                }
                ack.executeBatch();
            }
            c.commit();
        } catch (Exception e) {
            c.rollback();
            throw e;
        } finally {
            pool.give(c);
        }
        synchronized (ACK) { ACK.recordValue(Math.max(1, (System.nanoTime() - t) / 1_000)); }
    }

    static double p(Histogram h, double pct) {
        synchronized (h) { return h.getValueAtPercentile(pct) / 1000.0; }
    }

    static String summary(Histogram h) {
        synchronized (h) {
            return "n=%,d p50=%.2f p90=%.2f p99=%.2f p99.9=%.2f max=%.2f".formatted(h.getTotalCount(),
                    h.getValueAtPercentile(50) / 1000.0, h.getValueAtPercentile(90) / 1000.0, h.getValueAtPercentile(99) / 1000.0,
                    h.getValueAtPercentile(99.9) / 1000.0, h.getMaxValue() / 1000.0);
        }
    }

    static void report(String phase, String line) {
        String out = "[" + phase + " " + Instant.now() + "] " + line;
        System.out.println(out);
        try {
            Files.writeString(OUT.resolve("manifest-benchmark.txt"), out + "\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private ManifestBenchmark() {
    }
}
