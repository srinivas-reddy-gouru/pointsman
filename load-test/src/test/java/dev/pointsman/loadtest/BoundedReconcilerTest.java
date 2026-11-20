package dev.pointsman.loadtest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DIFFERENTIAL PROOF OF THE BOUNDED RECONCILER (2 October 2026). The same evidence is reconciled by the in-memory
 * reconciler and by the bounded engine at several bucket counts; every category's severity and exact count, every
 * key (where the in-memory sample is complete), every money bucket, every population and every input problem must be
 * IDENTICAL. Only key ORDER may differ (bucket order instead of file order), so keys are compared as sorted lists -
 * the documented normalisation. The fixtures carry every anomaly class the rules know: duplicates, missing rows,
 * mismatched amounts and identities, malformed records, pending journal records, intents, receipts and manifest
 * defects, so a difference cannot hide behind clean data.
 */
class BoundedReconcilerTest {

    static final String CALL = "0.000035";
    static final String LEDGER_HEADER = ReconcilerTest.LEDGER_HEADER;
    static final String DISPATCH_HEADER = ReconcilerTest.DISPATCH_HEADER;
    static final String RSV_HEADER = ReconcilerTest.RSV_HEADER + ",apply_status";
    static final String CHARGE_HEADER = ReconcilerTest.CHARGE_HEADER;
    static final String[] COHORTS = {"syn", "hit", "sse", "ssl", "ssc", "syc", "big"};

    /** A seeded mixed run of {@code n} requests with every anomaly class injected at fixed strides. */
    static void fixture(Path dir, int n, long seed, boolean v2) throws IOException {
        Random rnd = new Random(seed);
        Path capture = Files.createDirectories(dir.resolve("capture"));
        List<String> clients = new ArrayList<>();
        List<String> ledger = new ArrayList<>();
        List<String> dispatches = new ArrayList<>();
        List<String> reservations = new ArrayList<>();
        List<String> charges = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String cohort = COHORTS[i % COHORTS.length];
            String cid = "lts-d-" + cohort + "-A-" + i;
            String rid = "R" + i;
            String did = "D" + i;
            String status = "200";
            String code = "(none)";
            String echoed = "yes";
            String cache = cohort.equals("hit") ? "HIT-L1" : "MISS";
            String chunks = cohort.startsWith("ss") ? "6" : "0";
            String done = cohort.startsWith("ss") && !cohort.equals("ssc") ? "yes" : "no";
            String cancelled = cohort.equals("ssc") || cohort.equals("syc") ? "yes" : "no";
            String origin = cohort.equals("hit") ? "CACHE" : "UPSTREAM";
            String provenance = cohort.equals("ssc") ? "ESTIMATED" : "OBSERVED";
            String cost = cohort.equals("hit") ? "0.000000" : cohort.equals("ssc") ? "0.000004" : CALL;
            String attempt = cohort.equals("hit") ? "" : did;
            if (cohort.equals("syc")) { status = "-1"; code = "client_abort"; echoed = "no"; }
            boolean writeLedger = true;
            boolean writeDispatch = !cohort.equals("hit");
            // ---- injected anomalies, by stride
            if (i % 97 == 3) writeLedger = false;                                   // served without settlement
            if (i % 89 == 5) { status = "503"; code = "overloaded"; writeLedger = false; writeDispatch = false; }
            if (i % 83 == 7) { status = "503"; code = "accounting_unavailable"; writeLedger = false; writeDispatch = false; }
            if (i % 79 == 11) cost = "abc";                                          // unparseable cost
            if (i % 73 == 13 && writeDispatch) dispatches.add(dispatch("D" + i + "x", rid, 2, "OBSERVED", CALL)); // retry
            if (i % 71 == 17 && writeDispatch) dispatches.add(dispatch("D" + i + "n", rid, 2, "NOT_SENT", "0.000010")); // NOT_SENT with usage
            if (i % 67 == 19 && writeDispatch) dispatches.add(dispatch("D" + i + "u", rid, 2, "UNKNOWN", "")); // UNKNOWN, unresolved
            if (i % 61 == 23 && writeDispatch) dispatches.add(dispatch("D" + i + "w", rid, 2, "WEIRD", ""));  // outcome not documented
            String gateway = status.equals("-1") ? "" : rid;
            clients.add(String.join(",", cid, cohort, "MEASURED", "A", Long.toString(1_700_000_000_000L + i), "40",
                    status, code, echoed, cache, chunks, done, cancelled, "60", Long.toString(i), "0", "0")
                    + (v2 ? "," + gateway : ""));
            if (writeDispatch) {
                String dcost = i % 59 == 29 ? "0.000099" : (cohort.equals("ssc") ? "0.000004" : CALL);   // settled cost differs
                dispatches.add(dispatch(did, rid, 1, cohort.equals("ssc") ? "ESTIMATED" : "OBSERVED", dcost));
            }
            if (writeLedger) {
                ledger.add(String.join(",", rid, rid, cid, attempt, origin, provenance, "200", "", cost, "75",
                        cohort.equals("hit") ? "true" : "false"));
                if (i % 53 == 31) ledger.add(String.join(",", "E" + i + "d", rid, cid, attempt, origin, provenance, "200",
                        "", cost, "75", "false"));                                   // duplicate row / settlement
                if (!cost.equals("abc")) {
                    long micros = new BigDecimal(cost).movePointRight(6).longValueExact();
                    String state = i % 47 == 37 ? "ADMITTED" : "SETTLED";
                    String apply = i % 43 == 41 ? "LEGACY_UNKNOWN" : i % 41 == 2 ? "OWED" : "APPLIED";
                    reservations.add(String.join(",", "A" + i, rid, "{t}:k1", "1", state, apply, Long.toString(micros), ""));
                    reservations.add(String.join(",", "B" + i, rid, "{t}:k2", "1", "SETTLED", "APPLIED", Long.toString(micros), ""));
                    long charge = i % 37 == 5 ? micros + 1 : micros;                 // charge amount differs
                    if (i % 31 != 7) charges.add(String.join(",", rid, "A" + i, "{t}:k1", "rule", "b", Long.toString(charge), "1"));
                    charges.add(String.join(",", i % 29 == 3 ? "R-other" : rid, "B" + i, i % 23 == 4 ? "{t}:kX" : "{t}:k2",
                            "rule", "b", Long.toString(micros), "1"));
                    if (i % 19 == 6) charges.add(String.join(",", rid, "B" + i, "{t}:k2", "rule", "b", Long.toString(micros), "1"));
                }
            }
            if (rnd.nextInt(500) == 0) ledger.add(String.join(",", "U" + i, "RU" + i, "", "", "UPSTREAM", "OBSERVED",
                    "200", "", CALL, "75", "false"));                                // unidentified
        }
        // rows that join nothing, an orphan charge, a reservation id shared by two requests, released holds
        ledger.add(String.join(",", "Enc", "Rnc", "lts-d-unknown-1", "Dnc", "UPSTREAM", "OBSERVED", "200", "", CALL, "75", "false"));
        dispatches.add(dispatch("Dorph", "Rorph", 1, "OBSERVED", CALL));                // attempt without settlement
        charges.add(String.join(",", "Rghost", "Zghost", "{t}:k1", "rule", "b", "35", "1"));
        reservations.add(String.join(",", "A1", "R8", "{t}:k1", "1", "SETTLED", "APPLIED", "35", ""));
        reservations.add(String.join(",", "Q9", "R9", "{t}:k1", "1", "RELEASED", "", "", "release_pending"));
        // malformed records: a short ledger row and a long reservation row
        ledger.add("Ebad,Rbad,lts-d-x");
        reservations.add("Abad,Rbad,{t}:k1,1,SETTLED,APPLIED,35,,extra,extra");

        write(dir.resolve("client-outcomes.csv"), SoakScenario.OutcomeLog.HEADER_V1 + (v2 ? ",gateway_request_id" : ""), clients);
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER, ledger);
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER, dispatches);
        write(capture.resolve("counter_reservation.csv"), RSV_HEADER, reservations);
        write(capture.resolve("usage_charges.csv"), CHARGE_HEADER, charges);
        // journals: a deferred settlement (no committed row), a conflicting copy of a committed row, a pending
        // dispatch, a request intent and a dispatch intent
        Files.writeString(capture.resolve("journal-replicas.txt"), "8080\n");
        Path j = Files.createDirectories(capture.resolve("journal-8080"));
        Files.writeString(j.resolve("R3.json"), ReconcilerTest.pendingSettlement("R3", "lts-d-ssl-A-3", "D3", CALL));
        // the epoch layout keeps records in slot directories (s00..sff); both engines walk them the same way
        Path slot = Files.createDirectories(j.resolve("s01"));
        Files.writeString(slot.resolve("R10.json"), ReconcilerTest.pendingSettlement("R10", "lts-d-ssl-A-10", "D10", "0.000099"));
        Files.writeString(slot.resolve("R17.D17s.dispatch.json"), "{\"dispatchId\":\"D17s\",\"requestId\":\"R17\",\"sequenceNo\":4,"
                + "\"outcome\":\"OBSERVED\",\"httpStatus\":200,\"promptTokens\":1,\"completionTokens\":1,\"costUsd\":0.000035,"
                + "\"usageProvenance\":\"OBSERVED\"}");
        // a pending settlement that breaks a ledger rule (UNKNOWN provenance, charged): pending rows are judged too
        Files.writeString(j.resolve("R294.json"), ReconcilerTest.pendingSettlement("R294", "lts-d-syn-A-294", "D294", CALL)
                .replace("\"usageProvenance\":\"OBSERVED\"", "\"usageProvenance\":\"UNKNOWN\""));
        Files.writeString(j.resolve("R14.D14p.dispatch.json"), "{\"dispatchId\":\"D14p\",\"requestId\":\"R14\",\"sequenceNo\":3,"
                + "\"outcome\":\"OBSERVED\",\"httpStatus\":200,\"promptTokens\":1,\"completionTokens\":1,\"costUsd\":0.000035,"
                + "\"usageProvenance\":\"OBSERVED\"}");
        Files.writeString(j.resolve("R15.intent"), "{\"requestId\":\"R15\",\"clientRequestId\":\"lts-d-ssl-A-15\"}");
        Files.writeString(j.resolve("R16.D16q.dispatch.intent"), "{\"dispatchId\":\"D16q\",\"requestId\":\"R16\"}");
        // receipts: most dispatches, one duplicated, one unknown to the capture
        StringBuilder json = new StringBuilder("{\"requests\":[");
        List<String> ids = new ArrayList<>();
        for (String d : dispatches) ids.add(d.substring(0, d.indexOf(',')));
        ids.removeIf(id -> id.hashCode() % 11 == 0);
        ids.add(ids.get(0));
        ids.add("Dnot-captured");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) json.append(',');
            json.append("{\"request\":{\"headers\":{\"X-Pointsman-Dispatch-Id\":\"").append(ids.get(i)).append("\"}}}");
        }
        Files.writeString(capture.resolve("provider-receipts.json"), json.append("]}").toString());
    }

    static String dispatch(String id, String request, int sequence, String outcome, String cost) {
        boolean noUsage = cost.isEmpty();
        return String.join(",", id, request, Integer.toString(sequence), outcome, outcome.equals("NOT_SENT") ? "" : "200",
                noUsage ? "" : "25", noUsage ? "" : "50", cost, outcome.equals("ESTIMATED") ? "ESTIMATED" : "OBSERVED");
    }

    static void write(Path path, String header, List<String> rows) throws IOException {
        StringBuilder text = new StringBuilder(header).append('\n');
        for (String row : rows) text.append(row).append('\n');
        Files.writeString(path, text.toString());
    }

    static Reconciler.Options options(boolean receipts) {
        return new Reconciler.Options(receipts, 0, "", false, Reconciler.Options.DEFAULT_PRE_ADMISSION, new BigDecimal(CALL));
    }

    /** Everything a report says, with key order normalised; keys only where the in-memory sample is complete. */
    static Map<String, Object> normalise(Reconciler.Report r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("verdict", r.verdict());
        out.put("input_problems", new TreeSet<>(r.inputProblems()));
        out.put("receipts", r.receiptsCaptured());
        Map<String, Object> categories = new TreeMap<>();
        for (String c : r.categories()) {
            List<String> keys = new ArrayList<>(r.keys(c));
            keys.sort(null);
            categories.put(c, List.of(r.severityOf(c), r.count(c),
                    r.count(c) <= Reconciler.Report.SAMPLE_LIMIT ? keys : "count>" + Reconciler.Report.SAMPLE_LIMIT));
        }
        out.put("categories", categories);
        Map<String, String> money = new TreeMap<>();
        r.moneyView().forEach((k, v) -> money.put(k, v.stripTrailingZeros().toPlainString()));
        out.put("money", money);
        out.put("populations", new TreeMap<>(r.populationsView()));
        out.put("scope", r.scope);
        return out;
    }

    static BoundedReconciler.Budget budget(Path work, long bucketBytes, long maxRows) {
        return new BoundedReconciler.Budget(bucketBytes, 256, maxRows, 1_000_000, work);
    }

    @Test
    @DisplayName("bounded = in-memory, exactly, on a small run with every anomaly class (all keys compared), at 1, several and many buckets")
    void smallRunIsIdenticalAtEveryBucketCount(@TempDir Path dir, @TempDir Path work) throws IOException {
        fixture(dir, 350, 1, true);
        Reconciler.Report memory = Reconciler.reconcileInMemory(dir, options(true));
        Map<String, Object> expected = normalise(memory);
        assertThat(memory.verdict()).isNotEqualTo("RECONCILED");   // the fixture really is broken
        assertThat(memory.count("duplicate_settlement")).isPositive();
        assertThat(memory.count("manifest_charge_amount_differs")).isPositive();
        assertThat(memory.count("deferred_request_settlement")).isPositive();
        assertThat(memory.count("unknown_provenance_row_charged")).isPositive();
        for (long bucketBytes : new long[] {Long.MAX_VALUE / 4, 4096, 256, 1}) {
            Reconciler.Report bounded = BoundedReconciler.reconcile(dir, options(true), budget(work, bucketBytes, 1_000_000));
            assertThat(normalise(bounded)).as("bucketBytes " + bucketBytes + " -> " + BoundedReconciler.LAST.get().buckets + " buckets")
                    .isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("bounded = in-memory on a capture-v1 run (no gateway_request_id column) and without receipts")
    void v1CaptureIsIdentical(@TempDir Path dir, @TempDir Path work) throws IOException {
        fixture(dir, 280, 7, false);
        Files.delete(dir.resolve("capture/provider-receipts.json"));
        assertThat(normalise(BoundedReconciler.reconcile(dir, options(false), budget(work, 512, 1_000_000))))
                .isEqualTo(normalise(Reconciler.reconcileInMemory(dir, options(false))));
    }

    @Test
    @DisplayName("bounded = in-memory on a larger run (categories beyond the sample limit compared by count), and the key sink receives EVERY key")
    void largerRunCountsAndMoneyIdenticalAndKeysComplete(@TempDir Path dir, @TempDir Path work) throws IOException {
        fixture(dir, 6000, 3, true);
        Map<String, Object> expected = normalise(Reconciler.reconcileInMemory(dir, options(true)));
        Map<String, Long> streamed = new TreeMap<>();
        Reconciler.Report bounded = BoundedReconciler.reconcile(dir, options(true), budget(work, 2048, 1_000_000),
                (category, level, key) -> streamed.merge(category, 1L, Long::sum));
        assertThat(normalise(bounded)).isEqualTo(expected);
        for (String c : bounded.categories()) {
            assertThat(streamed.getOrDefault(c, 0L)).as(c).isEqualTo((long) bounded.count(c));
        }
        assertThat(bounded.count("manifest_applied_operation")).isGreaterThan(Reconciler.Report.SAMPLE_LIMIT);
    }

    @Test
    @DisplayName("a reconciled (clean) run stays RECONCILED, identically")
    void cleanRunStaysReconciled(@TempDir Path dir, @TempDir Path work) throws IOException {
        Path capture = Files.createDirectories(dir.resolve("capture"));
        List<String> clients = new ArrayList<>(), ledger = new ArrayList<>(), dispatches = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            clients.add("lts-c-syn-A-" + i + ",syn,MEASURED,A," + i + ",30,200,(none),yes,MISS,0,no,no,60," + i + ",0,0");
            ledger.add("R" + i + ",R" + i + ",lts-c-syn-A-" + i + ",D" + i + ",UPSTREAM,OBSERVED,200,," + CALL + ",75,false");
            dispatches.add(dispatch("D" + i, "R" + i, 1, "OBSERVED", CALL));
        }
        write(dir.resolve("client-outcomes.csv"), SoakScenario.OutcomeLog.HEADER_V1, clients);
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER, ledger);
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER, dispatches);
        Reconciler.Report memory = Reconciler.reconcileInMemory(dir, options(false));
        Reconciler.Report bounded = BoundedReconciler.reconcile(dir, options(false), budget(work, 64, 1_000_000));
        assertThat(memory.verdict()).isEqualTo("RECONCILED");
        assertThat(normalise(bounded)).isEqualTo(normalise(memory));
    }

    @Test
    @DisplayName("an identity duplicated beyond the bucket budget is REFUSED (INCOMPLETE, said out loud) - never truncated, never loaded")
    void anOversizedBucketIsRefusedNotTruncated(@TempDir Path dir, @TempDir Path work) throws IOException {
        Path capture = Files.createDirectories(dir.resolve("capture"));
        List<String> dispatches = new ArrayList<>();
        for (int i = 0; i < 40; i++) dispatches.add(dispatch("D" + i, "Rhot", i + 1, "OBSERVED", CALL));
        write(dir.resolve("client-outcomes.csv"), ReconcilerTest.CLIENT_HEADER, List.of(ReconcilerTest.CLIENT_OK));
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER, List.of(ReconcilerTest.LEDGER_OK));
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER, dispatches);
        Reconciler.Report bounded = BoundedReconciler.reconcile(dir, options(false), budget(work, 1, 10));
        assertThat(bounded.verdict()).isEqualTo("INCOMPLETE");
        assertThat(bounded.inputProblems()).anyMatch(p -> p.contains("refused") && p.contains("holds 40 rows (budget 10)"));
    }

    @Test
    @DisplayName("missing, malformed and absent inputs are the same input problems in both engines")
    void inputProblemsAreTheSame(@TempDir Path dir, @TempDir Path work) throws IOException {
        fixture(dir, 120, 5, true);
        Files.delete(dir.resolve("capture/provider_dispatches.csv"));                  // absent table
        Files.writeString(dir.resolve("capture/usage_charges.csv"), "event_id,micros\nR1,35\n"); // missing columns
        assertThat(normalise(BoundedReconciler.reconcile(dir, options(true), budget(work, 128, 1_000_000))))
                .isEqualTo(normalise(Reconciler.reconcileInMemory(dir, options(true))));
    }

    @Test
    @DisplayName("the bounded engine never writes into the evidence, and removes its own bucket files")
    void evidenceUntouchedAndWorkRemoved(@TempDir Path dir, @TempDir Path work) throws Exception {
        fixture(dir, 200, 9, true);
        String before = digest(dir);
        BoundedReconciler.reconcile(dir, options(true), budget(work, 256, 1_000_000));
        assertThat(digest(dir)).isEqualTo(before);
        try (Stream<Path> left = Files.list(work)) {
            assertThat(left.toList()).isEmpty();
        }
    }

    @Test
    @DisplayName("the command writes EVERY violation and unexplained key to its category file, says so, and exits 31 when inputs are malformed")
    void commandStreamsCompleteKeyFiles(@TempDir Path dir, @TempDir Path out, @TempDir Path work) throws Exception {
        fixture(dir, 6000, 11, true);
        String before = digest(dir);
        int exit = BoundedReconcilerMain.run(dir, out.resolve("analysis"), options(true), budget(work, 4096, 1_000_000));
        assertThat(exit).as("the fixture carries malformed rows: an input problem outranks broken rules").isEqualTo(31);
        assertThat(digest(dir)).isEqualTo(before);
        var tree = new com.fasterxml.jackson.databind.ObjectMapper().readTree(out.resolve("analysis/reconciliation.bounded.json").toFile());
        assertThat(tree.get("verdict").asText()).isNotEqualTo("RECONCILED");
        int beyondSample = 0;
        for (var it = tree.get("categories").fields(); it.hasNext(); ) {
            var e = it.next();
            int count = e.getValue().get("count").asInt();
            if (e.getValue().get("severity").asText().equals(Reconciler.NOTE)) continue;
            assertThat(e.getValue().get("keys_complete").asBoolean()).as(e.getKey()).isEqualTo(true);
            Path keys = out.resolve("analysis").resolve(e.getValue().get("keys_file").asText());
            long lines = count == 0 ? 0 : Files.readAllLines(keys).size();
            assertThat(lines).as(e.getKey()).isEqualTo(count);
            if (count > Reconciler.Report.SAMPLE_LIMIT) beyondSample++;
        }
        assertThat(tree.get("money").size()).isPositive();
        assertThat(Files.readString(out.resolve("analysis/receipt.json"))).contains("\"outcome\" : \"" + tree.get("verdict").asText());

        // a VIOLATION category three times the in-RAM sample: 3000 served requests nobody settled
        Path wide = Files.createDirectories(out.resolve("wide/capture"));
        List<String> clients = new ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            clients.add("lts-c-syn-A-" + i + ",syn,MEASURED,A," + i + ",30,200,(none),yes,MISS,0,no,no,60," + i + ",0,0");
        }
        write(out.resolve("wide/client-outcomes.csv"), SoakScenario.OutcomeLog.HEADER_V1, clients);
        write(wide.resolve("usage_events.csv"), LEDGER_HEADER, List.of());
        write(wide.resolve("provider_dispatches.csv"), DISPATCH_HEADER, List.of());
        assertThat(BoundedReconcilerMain.run(out.resolve("wide"), out.resolve("wide-analysis"), options(false),
                budget(work, 4096, 1_000_000))).isEqualTo(30);
        var wideTree = new com.fasterxml.jackson.databind.ObjectMapper().readTree(out.resolve("wide-analysis/reconciliation.bounded.json").toFile());
        for (var it = wideTree.get("categories").fields(); it.hasNext(); ) {
            var e = it.next();
            int count = e.getValue().get("count").asInt();
            if (count <= Reconciler.Report.SAMPLE_LIMIT || e.getValue().get("severity").asText().equals(Reconciler.NOTE)) continue;
            beyondSample++;
            assertThat(e.getValue().get("sample_keys").size()).isEqualTo(Reconciler.Report.SAMPLE_LIMIT);
            assertThat(e.getValue().get("keys_complete").asBoolean()).isTrue();
            List<String> lines = Files.readAllLines(out.resolve("wide-analysis").resolve(e.getValue().get("keys_file").asText()));
            assertThat(lines).hasSize(count).doesNotHaveDuplicates();
        }
        assertThat(beyondSample).as("a category beyond the in-RAM sample is still complete on disk").isPositive();
    }

    @Test
    @DisplayName("the command refuses an output directory inside the evidence, and an engine failure leaves a receipt and exit 32")
    void commandRefusalsAndFailureReceipt(@TempDir Path dir, @TempDir Path out) throws Exception {
        fixture(dir, 50, 13, true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                BoundedReconcilerMain.run(dir, dir.resolve("analysis"), options(true), budget(out, 4096, 1_000_000)))
                .isInstanceOf(IllegalArgumentException.class);
        Path notADirectory = Files.writeString(out.resolve("work-is-a-file"), "x");
        int exit = BoundedReconcilerMain.run(dir, out.resolve("analysis"), options(true), budget(notADirectory, 4096, 1_000_000));
        assertThat(exit).isEqualTo(32);
        assertThat(Files.readString(out.resolve("analysis/receipt.json"))).contains("ENGINE FAILED");
        assertThat(out.resolve("analysis/reconciliation.bounded.json")).doesNotExist();
    }

    static String digest(Path dir) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted().toList()) {
                md.update(dir.relativize(p).toString().getBytes());
                if (Files.isRegularFile(p)) md.update(Files.readAllBytes(p));
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
