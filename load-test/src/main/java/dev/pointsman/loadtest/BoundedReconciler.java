package dev.pointsman.loadtest;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static dev.pointsman.loadtest.Reconciler.NOTE;
import static dev.pointsman.loadtest.Reconciler.UNEXPLAINED;
import static dev.pointsman.loadtest.Reconciler.blank;
import static dev.pointsman.loadtest.Reconciler.val;

/**
 * THE RECONCILER IN BOUNDED MEMORY (2 October 2026). The in-memory {@link Reconciler} retains every in-scope row of
 * five tables plus indexes over them; a 24-hour run's capture (29.6 million rows) exhausted a 2 GB heap in the driver
 * and a 10 GB heap in the post-run replay, and its reservation table (8,652,002 rows) was above the reader's retention
 * ceiling, so even unlimited heap could not have reconciled it completely.
 *
 * <p>This engine runs THE SAME RULE FUNCTIONS, unchanged, over hash buckets on disk. Every rule joins rows that share
 * one identity, so each family of rules is run on buckets keyed by that identity:
 * <ul>
 *   <li><b>R</b> (request_id): dispatch rules and attempts per request, ledger rules, attempts to ledger, and the
 *       reservation manifest (ledger, dispatches, reservations, and each charge routed to its reservation's request);</li>
 *   <li><b>A</b> (attempt_id = dispatch_id): charging relationships and settlement uniqueness by attempt;</li>
 *   <li><b>C</b> (client_request_id): clients to ledger, cohort settlements, uniqueness by client - each ledger row
 *       carrying its request's dispatches (id and cost) as an annotation written in the R pass;</li>
 *   <li><b>X</b> (counter_reservation_id): only to route each charge to the R bucket of its reservation's request.</li>
 * </ul>
 * Counts, money and populations are exact sums over buckets (BigDecimal); the manifest's per-counter comparison is made
 * once over the run's totals. Journals and provider receipts are bounded by their own capacity, not by the run: their
 * committed counterparts are fetched by identity during the single streaming pass over each table. Every table is
 * scanned ONCE through {@link Reconciler#scanTable}, so every input problem, scope rule and malformed-row report is
 * the in-memory reader's own. Only the ORDER of retained sample keys differs (bucket order instead of file order).
 *
 * <p>Memory is bounded by the bucket size, never by the run: the bucket count is derived from the largest input and a
 * byte budget; a bucket that still exceeds the row budget (one identity duplicated beyond it) is REFUSED as an input
 * problem - the verdict is INCOMPLETE - never truncated or loaded.
 */
final class BoundedReconciler {

    private BoundedReconciler() { }

    /** @param bucketBytes      raw CSV bytes of the largest input per bucket (derives the bucket count)
     *  @param maxBuckets       the bucket-count ceiling (each pass keeps one writer per bucket per family open)
     *  @param maxRowsPerBucket rows of one table in one bucket beyond which the bucket is refused, not loaded
     *  @param maxJournalRecords journal records held in memory before the journals are refused
     *  @param workRoot         where the bucket files live; a fresh directory below it is deleted afterwards */
    record Budget(long bucketBytes, int maxBuckets, long maxRowsPerBucket, long maxJournalRecords, Path workRoot) {
        static Budget fromSystem() {
            return new Budget(
                    longSetting("reconciler.bucketBytes", "RECONCILE_BUCKET_BYTES", 48L << 20),
                    (int) longSetting("reconciler.maxBuckets", "RECONCILE_MAX_BUCKETS", 256),
                    longSetting("reconciler.maxBucketRows", "RECONCILE_MAX_BUCKET_ROWS", 2_000_000),
                    longSetting("reconciler.maxJournalRecords", "RECONCILE_MAX_JOURNAL_RECORDS", 1_000_000),
                    Path.of(setting("reconciler.work", "RECONCILE_WORK", System.getProperty("java.io.tmpdir"))));
        }

        private static String setting(String property, String env, String fallback) {
            String p = System.getProperty(property);
            if (p != null && !p.isBlank()) return p.trim();
            String e = System.getenv(env);
            return e != null && !e.isBlank() ? e.trim() : fallback;
        }

        private static long longSetting(String property, String env, long fallback) {
            return Long.parseLong(setting(property, env, Long.toString(fallback)));
        }
    }

    /** What the last run did, for the caller's receipt: bucket counts, rows per family, refusals, peak bucket. */
    static final class Stats {
        int buckets;
        long largestBucketRows;
        final Map<String, Long> rows = new LinkedHashMap<>();
        final List<String> refusedBuckets = new ArrayList<>();
    }

    static final ThreadLocal<Stats> LAST = ThreadLocal.withInitial(Stats::new);

    static Reconciler.Report reconcile(Path evidence, Reconciler.Options options, Budget budget) throws IOException {
        return reconcile(evidence, options, budget, null);
    }

    static Reconciler.Report reconcile(Path evidence, Reconciler.Options options, Budget budget,
                                       Reconciler.Report.KeySink keySink) throws IOException {
        Reconciler.Report report = new Reconciler.Report();
        report.keySink = keySink;
        Stats stats = new Stats();
        LAST.set(stats);
        Path work = Files.createTempDirectory(Files.createDirectories(budget.workRoot()), "reconcile-");
        try {
            run(evidence, options, budget, report, stats, work);
        } finally {
            deleteRecursively(work);
        }
        return report;
    }

    // ------------------------------------------------------------------ the run

    private static void run(Path evidence, Reconciler.Options options, Budget budget, Reconciler.Report report,
                            Stats stats, Path work) throws IOException {
        Path capture = evidence.resolve("capture");
        if (options.requireCapture()) Reconciler.checkCaptureArtifacts(capture, report);
        Reconciler.SeedManifest seed = Reconciler.readSeedManifest(evidence, report);

        Path clientsCsv = evidence.resolve("client-outcomes.csv");
        Path ledgerCsv = capture.resolve("usage_events.csv");
        Path dispatchCsv = capture.resolve("provider_dispatches.csv");
        Path reservationCsv = capture.resolve("counter_reservation.csv");
        Path chargeCsv = capture.resolve("usage_charges.csv");
        long largest = 0;
        for (Path p : List.of(clientsCsv, ledgerCsv, dispatchCsv, reservationCsv, chargeCsv)) {
            if (Files.isRegularFile(p)) largest = Math.max(largest, Files.size(p));
        }
        int buckets = 1;
        while (buckets < budget.maxBuckets() && (long) buckets * budget.bucketBytes() < largest) buckets <<= 1;
        stats.buckets = buckets;
        final int p = buckets;

        // Journals first, but only their IDENTITIES: what they hold is bounded by their capacity, and the committed
        // rows they can be matched against are fetched during the one pass over each table below.
        Set<String> journalIds = Reconciler.journalLookupIds(capture, budget.maxJournalRecords(), report);
        boolean journalRefused = journalIds == null;
        if (journalRefused) journalIds = Set.of();
        Map<String, List<Map<String, String>>> committedByEvent = new LinkedHashMap<>();
        Map<String, List<Map<String, String>>> committedByDispatch = new LinkedHashMap<>();
        Set<String> journalRequestIds = new LinkedHashSet<>();
        final Set<String> ids = journalIds;

        // ---- clients -> C
        Families fam = new Families(work, p, budget.maxRowsPerBucket(), stats);
        long[] clientCount = {0};
        boolean[] cohortColumn = {false};
        try (Writers c = fam.writers("C", "clients")) {
            Reconciler.scanTable(clientsCsv, Reconciler.CLIENT_COLUMNS, report, Reconciler.ALL, null, null, row -> {
                if (clientCount[0]++ == 0) cohortColumn[0] = row.containsKey("cohort");
                c.write(val(row, "client_request_id"), row);
            });
        }
        report.setPopulation("client_requests", clientCount[0]);

        // ---- ledger (scope and seed exactly as reconcileInMemory) -> R by request, A by attempt
        String marker = seed != null ? seed.marker() : Reconciler.SEED_MARKER;
        List<String> ledgerRequired = new ArrayList<>(Reconciler.LEDGER_COLUMNS);
        Reconciler.RowScope ledgerScope;
        if (seed != null) {
            ledgerRequired.add("id");
            ledgerRequired.add("trace_id");
            ledgerScope = Reconciler.idScope(seed.maxIdAfterSeed());
            report.scope = "ledger rows with id > " + seed.maxIdAfterSeed()
                    + " (seed manifest boundary, captured after seeding completed)";
        } else if (!blank(options.since())) {
            ledgerScope = Reconciler.timeScope(options.since(), "created_at");
            report.scope = "ledger rows created at or after " + options.since()
                    + " (no seed manifest: unidentified rows are reported, never assumed to be seed)";
        } else {
            ledgerScope = Reconciler.ALL;
            report.scope = "every retained ledger row (no seed manifest, no run start)";
        }
        long[] markedTotal = {0};
        long[] markedInScope = {0};
        long[] ledgerCount = {0};
        Set<String> ledgerColumns = new LinkedHashSet<>();
        report.declare("seeded_ledger_row", NOTE);
        try (Writers r = fam.writers("R", "ledger"); Writers a = fam.writers("A", "ledger")) {
            Reconciler.scanTable(ledgerCsv, ledgerRequired, report, ledgerScope, "ledger",
                    row -> { if (marker.equals(val(row, "trace_id"))) markedTotal[0]++; },
                    row -> {
                        if (!blank(marker) && marker.equals(val(row, "trace_id"))) {
                            markedInScope[0]++;
                            report.add("seeded_ledger_row", NOTE, val(row, "event_id"));
                            report.countIn("ledger_rows_seeded");
                            return;
                        }
                        if (ledgerCount[0]++ == 0 && row instanceof Reconciler.CompactRow compact) {
                            ledgerColumns.addAll(compact.columnIndex().keySet());
                        }
                        r.write(val(row, "request_id"), row);
                        String attempt = val(row, "attempt_id");
                        if (!blank(attempt)) a.write(attempt, row);
                        String event = val(row, "event_id");
                        if (!blank(event) && ids.contains(event)) {
                            committedByEvent.computeIfAbsent(event, k -> new ArrayList<>()).add(row);
                        }
                        String request = val(row, "request_id");
                        if (!blank(request) && ids.contains(request)) journalRequestIds.add(request);
                    });
        }
        if (seed != null) {
            if (markedInScope[0] > 0) {
                report.inputProblems.add(markedInScope[0] + " seed-marked rows lie above the manifest's id boundary "
                        + seed.maxIdAfterSeed() + ": the boundary was not taken after seeding completed");
            }
            if (markedTotal[0] != seed.rows()) {
                report.inputProblems.add("the seed manifest declares " + seed.rows() + " rows but the retained ledger "
                        + "carries " + markedTotal[0] + " rows with the seed marker");
            }
        }

        // ---- dispatches -> R by request, A by dispatch id
        Reconciler.RowScope dispatchScope = seed != null && seed.maxDispatchIdAfterSeed() >= 0
                ? Reconciler.idScope(seed.maxDispatchIdAfterSeed())
                : blank(options.since()) ? Reconciler.ALL : Reconciler.timeScope(options.since(), "dispatched_at");
        List<String> dispatchRequired = new ArrayList<>(Reconciler.DISPATCH_COLUMNS);
        if (seed != null && seed.maxDispatchIdAfterSeed() >= 0) dispatchRequired.add("id");
        long[] dispatchCount = {0};
        try (Writers r = fam.writers("R", "dispatches"); Writers a = fam.writers("A", "dispatches")) {
            Reconciler.scanTable(dispatchCsv, dispatchRequired, report, dispatchScope, "attempt", null, row -> {
                dispatchCount[0]++;
                r.write(val(row, "request_id"), row);
                a.write(val(row, "dispatch_id"), row);
                String id = val(row, "dispatch_id");
                if (!blank(id) && ids.contains(id)) committedByDispatch.computeIfAbsent(id, k -> new ArrayList<>()).add(row);
                String request = val(row, "request_id");
                if (!blank(request) && ids.contains(request)) journalRequestIds.add(request);
            });
        }
        report.setPopulation("ledger_rows", ledgerCount[0]);
        report.setPopulation("provider_attempts", dispatchCount[0]);

        // ---- journals (bounded): the same readJournals, against the committed rows the journals name
        Reconciler.JournalState journal = journalRefused
                ? new Reconciler.JournalState()
                : Reconciler.readJournals(capture, committedByEvent, committedByDispatch, journalRequestIds, report);
        committedByEvent.clear();
        committedByDispatch.clear();
        List<List<Map<String, String>>> pendingLedgerR = assign(journal.pendingRows, "request_id", p);
        List<List<Map<String, String>>> pendingLedgerA = assign(journal.pendingRows, "attempt_id", p);
        List<List<Map<String, String>>> pendingDispatchR = assign(journal.pendingDispatches, "request_id", p);
        List<List<Map<String, String>>> pendingDispatchA = assign(journal.pendingDispatches, "dispatch_id", p);

        // ---- manifest tables -> X (to route charges) and R
        boolean manifest = Reconciler.manifestDeclare(capture, report);
        Reconciler.ManifestTotals totals = new Reconciler.ManifestTotals();
        if (manifest) {
            try (Writers x = fam.writers("X", "reservations"); Writers r = fam.writers("R", "reservations")) {
                Reconciler.scanTable(reservationCsv, Reconciler.RESERVATION_COLUMNS, report, Reconciler.ALL, null, null, row -> {
                    totals.rows++;
                    x.write(val(row, "counter_reservation_id"), row);
                    r.write(val(row, "request_id"), row);
                });
            }
            try (Writers x = fam.writers("X", "charges")) {
                Reconciler.scanTable(chargeCsv, Reconciler.CHARGE_COLUMNS, report, Reconciler.ALL, null, null, row -> {
                    totals.charges++;
                    x.write(val(row, "counter_reservation_id"), row);
                });
            }
            // each charge to the R bucket(s) of its reservation's request(s) - once per bucket, as the in-memory index
            // holds it once; a charge with no reservation is never reached by the rules there either
            try (Writers r = fam.writers("R", "charges")) {
                for (int b = 0; b < p; b++) {
                    List<Map<String, String>> reservations = fam.load("X", "reservations", b, report);
                    List<Map<String, String>> charges = fam.load("X", "charges", b, report);
                    if (reservations == null || charges == null) continue;
                    Map<String, Set<Integer>> bucketsOfReservation = new HashMap<>();
                    for (Map<String, String> res : reservations) {
                        String request = res.get("request_id");
                        if (blank(request)) continue;
                        bucketsOfReservation.computeIfAbsent(res.get("counter_reservation_id"), k -> new LinkedHashSet<>())
                                .add(bucket(request, p));
                    }
                    for (Map<String, String> charge : charges) {
                        for (int target : bucketsOfReservation.getOrDefault(charge.get("counter_reservation_id"), Set.of())) {
                            r.writeTo(target, charge);
                        }
                    }
                }
            }
            fam.drop("X");
        }

        // ---- R: per-request rules; annotate each ledger row with its request's dispatches -> C
        boolean anyClients = clientCount[0] > 0;
        try (Writers c = fam.writers("C", "ledger")) {
            // the committed columns and every column a pending journal row carries, fixed before any row is written
            List<String> cHeader = new ArrayList<>(ledgerColumns);
            for (String[] f : Reconciler.REQUEST_FIELDS) if (!cHeader.contains(f[1])) cHeader.add(f[1]);
            c.annotatedHeader(cHeader);
            for (int b = 0; b < p; b++) {
                List<Map<String, String>> ledger = fam.load("R", "ledger", b, report);
                List<Map<String, String>> dispatches = fam.load("R", "dispatches", b, report);
                if (ledger == null || dispatches == null) continue;
                List<Map<String, String>> ledgerWithPending = new ArrayList<>(ledger);
                ledgerWithPending.addAll(pendingLedgerR.get(b));
                List<Map<String, String>> dispatchesWithPending = new ArrayList<>(dispatches);
                dispatchesWithPending.addAll(pendingDispatchR.get(b));
                Reconciler.checkDispatchRules(dispatchesWithPending, report);
                Reconciler.checkLedgerRules(ledgerWithPending, report);
                Reconciler.joinAttemptsToLedger(dispatchesWithPending, Reconciler.index(ledger, "request_id"), journal, report);
                if (manifest) {
                    List<Map<String, String>> reservations = fam.load("R", "reservations", b, report);
                    List<Map<String, String>> charges = fam.load("R", "charges", b, report);
                    if (reservations != null && charges != null) {
                        Reconciler.manifestAccumulate(reservations, charges, ledger, report, totals);
                    }
                }
                Map<String, List<Map<String, String>>> dispatchByRequest = Reconciler.index(dispatchesWithPending, "request_id");
                for (Map<String, String> row : ledgerWithPending) {
                    c.writeAnnotated(val(row, "client_request_id"), row, Reconciler.pending(row),
                            encodeDispatches(dispatchByRequest.getOrDefault(val(row, "request_id"), List.of())));
                }
            }
        }

        // ---- A: per-attempt rules
        for (int b = 0; b < p; b++) {
            List<Map<String, String>> ledger = fam.load("A", "ledger", b, report);
            List<Map<String, String>> dispatches = fam.load("A", "dispatches", b, report);
            if (ledger == null || dispatches == null) continue;
            List<Map<String, String>> ledgerWithPending = new ArrayList<>(ledger);
            ledgerWithPending.addAll(pendingLedgerA.get(b));
            List<Map<String, String>> dispatchesWithPending = new ArrayList<>(dispatches);
            dispatchesWithPending.addAll(pendingDispatchA.get(b));
            Reconciler.checkSettlementUniquenessByAttempt(ledgerWithPending, report);
            Reconciler.checkChargingRelationships(ledgerWithPending, Reconciler.index(dispatchesWithPending, "dispatch_id"),
                    journal, report);
        }
        fam.drop("A");

        // ---- C: per-client rules
        for (int b = 0; b < p; b++) {
            List<Map<String, String>> clients = fam.load("C", "clients", b, report);
            List<Map<String, String>> ledgerWithPending = fam.load("C", "ledger", b, report);
            if (clients == null || ledgerWithPending == null) continue;
            List<Map<String, String>> committed = new ArrayList<>();
            for (Map<String, String> row : ledgerWithPending) if (!Reconciler.pending(row)) committed.add(row);
            Reconciler.checkSettlementUniquenessByClient(ledgerWithPending, report);
            Reconciler.joinClientsToLedger(clients, committed, Reconciler.index(committed, "client_request_id"),
                    BoundedReconciler::decodeDispatches, anyClients, journal, options, report);
            Reconciler.checkCohortSettlements(clients, Reconciler.index(ledgerWithPending, "client_request_id"), options, report);
        }
        fam.drop("C");

        if (manifest) Reconciler.manifestFinalize(report, totals);
        // receipts are bounded by the fixture's cap; the dispatches are streamed from the R buckets
        Reconciler.readReceipts(capture, sink -> {
            for (int b = 0; b < p; b++) {
                List<Map<String, String>> dispatches = fam.load("R", "dispatches", b, report);
                if (dispatches != null) dispatches.forEach(sink);
                pendingDispatchR.get(b).forEach(sink);
            }
        }, journal, report, options);
        fam.drop("R");
        stats.rows.putAll(fam.rowsWritten);
    }

    // ------------------------------------------------------------------ buckets

    static int bucket(String key, int buckets) {
        int h = (key == null ? "" : key).hashCode();
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        h ^= h >>> 16;
        return Math.floorMod(h, buckets);
    }

    private static List<List<Map<String, String>>> assign(List<Map<String, String>> rows, String column, int buckets) {
        List<List<Map<String, String>>> out = new ArrayList<>();
        for (int b = 0; b < buckets; b++) out.add(new ArrayList<>());
        for (Map<String, String> row : rows) {
            String key = val(row, column);
            if ((column.equals("attempt_id") || column.equals("dispatch_id")) && blank(key)) continue;
            out.get(bucket(key, buckets)).add(row);
        }
        return out;
    }

    /** The request's dispatches as the client join needs them: id and cost, in order. */
    static String encodeDispatches(List<Map<String, String>> dispatches) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, String> d : dispatches) {
            if (sb.length() > 0) sb.append('\u001E');
            sb.append(nz(d.get("dispatch_id"))).append('\u001F').append(nz(d.get("cost_usd")));
        }
        return sb.toString();
    }

    static List<Map<String, String>> decodeDispatches(Map<String, String> row) {
        String encoded = row.get(ANNOTATION);
        if (encoded == null || encoded.isEmpty()) return List.of();
        List<Map<String, String>> out = new ArrayList<>();
        for (String one : encoded.split("\u001E", -1)) {
            int sep = one.indexOf('\u001F');
            Map<String, String> d = new HashMap<>(2);
            d.put("dispatch_id", one.substring(0, sep));
            d.put("cost_usd", one.substring(sep + 1));
            out.add(d);
        }
        return out;
    }

    static final String ANNOTATION = "_dispatches";

    private static String nz(String s) { return s == null ? "" : s; }

    /** Every bucket file of a family/table: [header file] + one data file per bucket; rows written in arrival order. */
    static final class Families {
        final Path root;
        final int buckets;
        final long maxRows;
        final Stats stats;
        final Map<String, Long> rowsWritten = new LinkedHashMap<>();
        final Map<String, long[]> perBucket = new HashMap<>();

        Families(Path root, int buckets, long maxRows, Stats stats) {
            this.root = root;
            this.buckets = buckets;
            this.maxRows = maxRows;
            this.stats = stats;
        }

        Writers writers(String family, String table) throws IOException {
            Path dir = Files.createDirectories(root.resolve(family).resolve(table));
            long[] counts = perBucket.computeIfAbsent(family + "/" + table, k -> new long[buckets]);
            return new Writers(this, family + "/" + table, dir, buckets, counts);
        }

        /** Null (and the bucket refused as an input problem) when it holds more rows than the budget allows. */
        List<Map<String, String>> load(String family, String table, int b, Reconciler.Report report) {
            String name = family + "/" + table;
            long[] counts = perBucket.get(name);
            long n = counts == null ? 0 : counts[b];
            stats.largestBucketRows = Math.max(stats.largestBucketRows, n);
            if (n > maxRows) {
                String refusal = name + " bucket " + b + " holds " + n + " rows (budget " + maxRows + ")";
                if (!stats.refusedBuckets.contains(refusal)) {
                    stats.refusedBuckets.add(refusal);
                    report.inputProblems.add("the bounded reconciler refused " + refusal + ": one identity or a skew "
                            + "beyond the memory budget; its rows are NOT reconciled (raise RECONCILE_MAX_BUCKET_ROWS "
                            + "deliberately, with the heap to match)");
                }
                return null;
            }
            Path dir = root.resolve(family).resolve(table);
            Path data = dir.resolve(b + ".bin");
            List<Map<String, String>> rows = new ArrayList<>((int) Math.min(n, Integer.MAX_VALUE));
            if (!Files.exists(data)) return rows;
            try {
                List<String> header = Files.readAllLines(dir.resolve("header"), StandardCharsets.UTF_8);
                Map<String, Integer> index = new LinkedHashMap<>();
                for (String column : header) index.put(column, index.size());
                try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(data), 1 << 16))) {
                    while (true) {
                        int fields;
                        try {
                            fields = in.readInt();
                        } catch (EOFException e) {
                            break;
                        }
                        String[] values = new String[fields];
                        for (int i = 0; i < fields; i++) {
                            int len = in.readInt();
                            if (len < 0) continue;
                            byte[] bytes = new byte[len];
                            in.readFully(bytes);
                            values[i] = new String(bytes, StandardCharsets.UTF_8);
                        }
                        rows.add(new Reconciler.CompactRow(index, values));
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return rows;
        }

        void drop(String family) throws IOException {
            deleteRecursively(root.resolve(family));
        }
    }

    static final class Writers implements AutoCloseable {
        private final Families families;
        private final String name;
        private final Path dir;
        private final DataOutputStream[] out;
        private final long[] counts;
        private List<String> header;
        private boolean annotated;

        Writers(Families families, String name, Path dir, int buckets, long[] counts) {
            this.families = families;
            this.name = name;
            this.dir = dir;
            this.out = new DataOutputStream[buckets];
            this.counts = counts;
        }

        void write(String key, Map<String, String> row) {
            writeTo(bucket(key, out.length), row);
        }

        void writeTo(int b, Map<String, String> row) {
            fix(row, false);
            emit(b, row, false, null);
        }

        void writeAnnotated(String key, Map<String, String> row, boolean pending, String dispatches) {
            fix(row, true);
            emit(bucket(key, out.length), row, pending, dispatches);
        }

        /** An annotated family's header, fixed explicitly so a pending journal row never defines it. */
        void annotatedHeader(List<String> columns) {
            header = new ArrayList<>(columns);
            if (!header.contains(Reconciler.PENDING)) header.add(Reconciler.PENDING);
            header.add(ANNOTATION);
            annotated = true;
            try {
                Files.write(dir.resolve("header"), header, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** The header is the first row's columns: every row of one scanned table shares them. */
        private void fix(Map<String, String> row, boolean annotate) {
            if (header != null) return;
            header = new ArrayList<>();
            if (row instanceof Reconciler.CompactRow compact) {
                header.addAll(compact.columnIndex().keySet());
            } else {
                header.addAll(row.keySet());
            }
            for (String extra : List.of(Reconciler.PENDING)) if (annotate && !header.contains(extra)) header.add(extra);
            if (annotate) header.add(ANNOTATION);
            annotated = annotate;
            try {
                Files.write(dir.resolve("header"), header, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private void emit(int b, Map<String, String> row, boolean pending, String dispatches) {
            try {
                if (out[b] == null) {
                    out[b] = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(dir.resolve(b + ".bin")), 1 << 15));
                }
                DataOutputStream o = out[b];
                o.writeInt(header.size());
                for (String column : header) {
                    String v;
                    if (annotated && column.equals(ANNOTATION)) v = dispatches;
                    else if (annotated && column.equals(Reconciler.PENDING)) v = pending ? "yes" : row.get(Reconciler.PENDING);
                    else v = row.get(column);
                    if (v == null) {
                        o.writeInt(-1);
                    } else {
                        byte[] bytes = v.getBytes(StandardCharsets.UTF_8);
                        o.writeInt(bytes.length);
                        o.write(bytes);
                    }
                }
                counts[b]++;
                families.rowsWritten.merge(name, 1L, Long::sum);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void close() throws IOException {
            IOException first = null;
            for (DataOutputStream o : out) {
                if (o == null) continue;
                try {
                    o.close();
                } catch (IOException e) {
                    if (first == null) first = e;
                }
            }
            if (first != null) throw first;
        }
    }

    static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

}
