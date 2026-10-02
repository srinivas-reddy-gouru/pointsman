package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * RECONCILIATION over a retained evidence directory.
 *
 * <p><b>What this answers, per logical request.</b> Which physical attempts it made; which of those the provider
 * actually received; what usage was observed, estimated or unknown; whether settlement was committed, deferred,
 * rejected or unresolved; and which ledger entry belongs to each attempt. It runs over the CSVs and journal copies
 * {@code capture_evidence} retains, NOT over a live database.
 *
 * <p><b>The identities are the ones the gateway already mints.</b> {@code X-Request-ID} ->
 * {@code usage_events.client_request_id} -> {@code usage_events.request_id} -> {@code usage_events.attempt_id},
 * which IS {@code provider_dispatches.dispatch_id}, which IS the {@code X-Pointsman-Dispatch-Id} header value the
 * provider fixture records.
 *
 * <p><b>The verdict (review of 16 September).</b> The first version failed only on categories labelled VIOLATION
 * and printed everything else, including a served 2xx with no settlement anywhere and a ledger charge that
 * disagreed with its attempt - and exited 0 for both. A reconciliation that counts a gap and then passes is not a
 * gate. There are now three severities, and two of them fail:
 * <ul>
 *   <li>{@link #VIOLATION} - a documented rule is broken. Fails.</li>
 *   <li>{@link #UNEXPLAINED} - a fact that did not join and has no documented explanation. Fails, because an
 *       unexplained gap in accounting evidence is exactly what qualification exists to refuse.</li>
 *   <li>{@link #NOTE} - observed and EXPLAINED by a documented rule: a request shed at intake before any work, a
 *       settlement still durably in a replica's journal, a retry. Does not fail.</li>
 * </ul>
 * A case moves from UNEXPLAINED to NOTE only by naming the rule that explains it. What is still refused: ledger
 * rows equal to client 2xx, one row per attempt, and aggregate spend equal to aggregate attempt cost across retries
 * and cancellations. What is enforced instead is the charging relationship of each settled attempt.
 *
 * <p><b>Seed provenance.</b> Seeded rows are identified by EXPLICIT retained evidence - the seed's {@code trace_id}
 * marker and a seed manifest recording the marked row count and {@code max(id)} captured after seeding completed -
 * never by missing metadata. A row lacking identity is a row lacking identity; calling it seed because it looks like
 * one hid an unidentified charge in review. With a manifest, the ledger is scoped by that id boundary; without one,
 * any unidentified row stays unexplained.
 */
public final class Reconciler {

    static final String VIOLATION = "VIOLATION";
    static final String UNEXPLAINED = "UNEXPLAINED";
    static final String NOTE = "NOTE";

    static final String DISPATCH_HEADER = "X-Pointsman-Dispatch-Id";
    /** Written into usage_events.trace_id by the ledger seed, and nowhere else. */
    static final String SEED_MARKER = "pointsman-ledger-seed";

    static final Set<String> DISPATCH_OUTCOMES =
            Set.of("OBSERVED", "ESTIMATED", "ERROR_RESPONSE", "UNKNOWN", "NOT_SENT");
    /** Left the gateway, or may have. NOT_SENT is the only outcome proven not to have. */
    static final Set<String> REACHED_OR_MAY_HAVE = Set.of("OBSERVED", "ESTIMATED", "ERROR_RESPONSE", "UNKNOWN");
    /** The provider ANSWERED these, so a captured receipt journal must contain them. */
    static final Set<String> ANSWERED = Set.of("OBSERVED", "ESTIMATED", "ERROR_RESPONSE");
    static final Set<String> ORIGINS = Set.of("UPSTREAM", "COALESCED", "CACHE");
    static final Set<String> PROVENANCES = Set.of("OBSERVED", "ESTIMATED", "UNKNOWN");

    /** Only the columns the checks READ are required. Requiring the fault harness's `class`, `phase` and `replica`
     *  refused the soak's outcomes (which carry `cohort` instead) as incomplete without checking anything. */
    static final List<String> CLIENT_COLUMNS =
            List.of("client_request_id", "http_status", "error_code", "id_echoed");
    static final List<String> LEDGER_COLUMNS =
            List.of("event_id", "request_id", "client_request_id", "attempt_id", "origin", "usage_provenance",
                    "status", "error_type", "cost_usd", "total_tokens", "cache_hit");
    static final List<String> DISPATCH_COLUMNS =
            List.of("dispatch_id", "request_id", "sequence_no", "outcome", "http_status",
                    "prompt_tokens", "completion_tokens", "cost_usd", "usage_provenance");

    private Reconciler() { }

    // ------------------------------------------------------------------ options

    /**
     * @param requireReceipts    the fault profile MUST prove which sends the provider received; a missing or
     *                           truncated receipt journal fails it. A profile that declares it keeps none passes
     *                           false, and the limit is stated in the report.
     * @param receiptCap         the fixture's bounded journal size; a count at or above it is truncated evidence.
     * @param since              run start in psql's rendering ("2026-09-16 14:03:46", space separator), used when
     *                           no seed manifest provides an id boundary. "" for no time scoping.
     * @param requireCapture     demand the capture artefacts themselves: a shared snapshot, a complete capture
     *                           status, and a dump whose checksum matches.
     * @param preAdmissionCodes  error codes of 503 refusals issued before admission, which write no ledger row
     *                           by design (IntakeBackpressureFilter sheds before any work is done).
     * @param expectedCallCost   the provider stub's fixed charge for one completed call, when the profile knows it;
     *                           null when it does not, and the per-cohort money check is then not made.
     */
    public record Options(boolean requireReceipts, long receiptCap, String since, boolean requireCapture,
                          Set<String> preAdmissionCodes, BigDecimal expectedCallCost) {

        static final Set<String> DEFAULT_PRE_ADMISSION = Set.of("overloaded");

        public Options(boolean requireReceipts, long receiptCap, String since, boolean requireCapture,
                       Set<String> preAdmissionCodes) {
            this(requireReceipts, receiptCap, since, requireCapture, preAdmissionCodes, null);
        }

        static Options fromEnv() {
            String callCost = SoakScenario.env("RECONCILE_EXPECTED_CALL_COST", "");
            return new Options(
                    !SoakScenario.env("RECONCILE_REQUIRE_RECEIPTS", "1").equals("0"),
                    number(SoakScenario.env("FIXTURE_JOURNAL_ENTRIES", "150000")),
                    SoakScenario.env("RECONCILE_SINCE", ""),
                    !SoakScenario.env("RECONCILE_REQUIRE_CAPTURE", "1").equals("0"),
                    codes(SoakScenario.env("RECONCILE_PRE_ADMISSION_CODES", "overloaded")),
                    callCost.isBlank() ? null : new BigDecimal(callCost.trim()));
        }

        static Set<String> codes(String csv) {
            Set<String> out = new LinkedHashSet<>();
            for (String c : csv.split(",")) if (!c.isBlank()) out.add(c.trim());
            return out;
        }
    }

    // ------------------------------------------------------------------ the report

    public static final class Report {
        /** Keys retained per category. Counts stay exact; only the sample list is bounded, so a pathological
         *  input cannot turn five million flagged rows into five million retained strings. */
        static final int SAMPLE_LIMIT = 1000;

        private final Map<String, Long> counts = new LinkedHashMap<>();
        private final Map<String, List<String>> samples = new LinkedHashMap<>();
        private final Map<String, String> severity = new LinkedHashMap<>();
        private final Map<String, BigDecimal> money = new LinkedHashMap<>();
        private final Map<String, Long> populations = new LinkedHashMap<>();
        final List<String> inputProblems = new ArrayList<>();
        boolean receiptsCaptured;
        String scope = "every retained row";
        /** Optional: receives EVERY key of every category, so complete identities never depend on SAMPLE_LIMIT
         *  (bounded reconciliation, 2 October 2026). Null for the in-memory reconciler, which keeps its behaviour. */
        KeySink keySink;

        interface KeySink { void accept(String category, String level, String key); }

        void add(String category, String level, String key) {
            declare(category, level);
            counts.merge(category, 1L, Long::sum);
            List<String> list = samples.get(category);
            if (list.size() < SAMPLE_LIMIT) list.add(key);
            if (keySink != null) keySink.accept(category, level, key);
        }

        /** Declare a category that legitimately has no members, so "absent" never reads as "never looked". */
        void declare(String category, String level) {
            counts.putIfAbsent(category, 0L);
            samples.computeIfAbsent(category, k -> new ArrayList<>());
            severity.put(category, level);
        }

        void addMoney(String bucket, BigDecimal amount) {
            money.merge(bucket, amount == null ? BigDecimal.ZERO : amount, BigDecimal::add);
        }

        void countIn(String bucket) { populations.merge(bucket, 1L, Long::sum); }

        void setPopulation(String bucket, long value) { populations.put(bucket, value); }

        public int count(String category) { return (int) Math.min(Integer.MAX_VALUE, counts.getOrDefault(category, 0L)); }
        public List<String> keys(String category) { return List.copyOf(samples.getOrDefault(category, List.of())); }
        public Set<String> categories() { return counts.keySet(); }
        public String severityOf(String category) { return severity.get(category); }
        public List<String> inputProblems() { return List.copyOf(inputProblems); }
        public boolean receiptsCaptured() { return receiptsCaptured; }
        public BigDecimal money(String bucket) { return money.getOrDefault(bucket, BigDecimal.ZERO); }
        public long population(String bucket) { return populations.getOrDefault(bucket, 0L); }
        /** Read-only views for exact comparison of two reports (BoundedReconcilerTest). */
        Map<String, BigDecimal> moneyView() { return java.util.Collections.unmodifiableMap(money); }
        Map<String, Long> populationsView() { return java.util.Collections.unmodifiableMap(populations); }

        public int total(String level) {
            long n = 0;
            for (Map.Entry<String, String> e : severity.entrySet()) {
                if (e.getValue().equals(level)) n += counts.getOrDefault(e.getKey(), 0L);
            }
            return (int) Math.min(Integer.MAX_VALUE, n);
        }

        public boolean hasViolations() { return total(VIOLATION) > 0; }

        /** THE verdict: complete inputs, no broken rule, and nothing left unexplained. */
        public boolean qualifies() {
            return inputProblems.isEmpty() && total(VIOLATION) == 0 && total(UNEXPLAINED) == 0;
        }

        public String verdict() {
            if (!inputProblems.isEmpty()) return "INCOMPLETE";
            if (total(VIOLATION) > 0) return "RULES BROKEN";
            if (total(UNEXPLAINED) > 0) return "UNEXPLAINED GAPS";
            return "RECONCILED";
        }
    }

    // ------------------------------------------------------------------ entry points

    public static void main(String[] args) throws IOException {
        Path evidence = Path.of(args.length > 0 ? args[0] : SoakScenario.env("EVIDENCE", "out"));
        Options options = Options.fromEnv();
        Report report;
        if (SoakScenario.env("RECONCILE_MODE", "memory").equals("bounded")) {
            // Bounded (2 October 2026): exact, with memory set by the bucket budget instead of the run's length; every
            // VIOLATION and UNEXPLAINED key is streamed to reconciliation-keys/ beside the report.
            try (BoundedReconcilerMain.KeyFiles keys = new BoundedReconcilerMain.KeyFiles(evidence.resolve("reconciliation-keys"), false)) {
                report = BoundedReconciler.reconcile(evidence, options, BoundedReconciler.Budget.fromSystem(), keys);
            } catch (RuntimeException e) {
                System.out.println("RECONCILIATION FAILED: " + e);
                System.exit(32);
                return;
            }
        } else {
            report = reconcile(evidence, options);
        }
        String text = render(evidence, report, options.requireReceipts());
        try {
            Files.createDirectories(evidence);
            Files.writeString(evidence.resolve("reconciliation.txt"), text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("RECONCILIATION RETENTION FAILED: " + e);
        }
        System.out.println(text);
        if (!report.inputProblems.isEmpty()) {
            System.out.println("RECONCILIATION INCOMPLETE: required inputs missing or malformed");
            System.exit(31);
        }
        // Exit zero ONLY for a reconciled run. An unexplained gap is a failure, not a footnote.
        System.exit(report.qualifies() ? 0 : 30);
    }

    public static Report reconcile(Path evidence) throws IOException {
        return reconcile(evidence, new Options(false, 150000, "", false, Options.DEFAULT_PRE_ADMISSION));
    }

    public static Report reconcile(Path evidence, boolean requireReceipts) throws IOException {
        return reconcile(evidence, new Options(requireReceipts,
                number(SoakScenario.env("FIXTURE_JOURNAL_ENTRIES", "150000")),
                SoakScenario.env("RECONCILE_SINCE", ""), false, Options.DEFAULT_PRE_ADMISSION));
    }

    public static Report reconcile(Path evidence, boolean requireReceipts, long receiptCap) throws IOException {
        return reconcile(evidence, new Options(requireReceipts, receiptCap, "", false, Options.DEFAULT_PRE_ADMISSION));
    }

    public static Report reconcile(Path evidence, boolean requireReceipts, long receiptCap, String since)
            throws IOException {
        return reconcile(evidence, new Options(requireReceipts, receiptCap, since, false,
                Options.DEFAULT_PRE_ADMISSION));
    }

    /** {@code -Dreconciler.mode=bounded} routes every reconcile(...) call through {@link BoundedReconciler} - how the
     *  whole existing test suite is run a second time against the bounded engine. Unset, nothing changes. */
    public static Report reconcile(Path evidence, Options options) throws IOException {
        if ("bounded".equals(System.getProperty("reconciler.mode"))) {
            return BoundedReconciler.reconcile(evidence, options, BoundedReconciler.Budget.fromSystem());
        }
        return reconcileInMemory(evidence, options);
    }

    static Report reconcileInMemory(Path evidence, Options options) throws IOException {
        Report report = new Report();
        Path capture = evidence.resolve("capture");

        if (options.requireCapture()) checkCaptureArtifacts(capture, report);
        SeedManifest seed = readSeedManifest(evidence, report);

        List<Map<String, String>> clients =
                readTable(evidence.resolve("client-outcomes.csv"), CLIENT_COLUMNS, report, ALL, null, null);

        // Ledger scope. With a seed manifest the boundary is an id captured AFTER seeding completed and BEFORE any
        // traffic, which separates seed from run exactly. Without one, time scoping is the fallback - and because
        // the seed spreads created_at up to the moment it ran, a boundary taken before seeding finished does NOT
        // separate them; that is why unidentified rows are reported rather than assumed to be seed.
        String marker = seed != null ? seed.marker() : SEED_MARKER;
        List<String> ledgerRequired = new ArrayList<>(LEDGER_COLUMNS);
        RowScope ledgerScope;
        if (seed != null) {
            ledgerRequired.add("id");
            ledgerRequired.add("trace_id");
            ledgerScope = idScope(seed.maxIdAfterSeed());
            report.scope = "ledger rows with id > " + seed.maxIdAfterSeed()
                    + " (seed manifest boundary, captured after seeding completed)";
        } else if (!blank(options.since())) {
            ledgerScope = timeScope(options.since(), "created_at");
            report.scope = "ledger rows created at or after " + options.since()
                    + " (no seed manifest: unidentified rows are reported, never assumed to be seed)";
        } else {
            ledgerScope = ALL;
            report.scope = "every retained ledger row (no seed manifest, no run start)";
        }
        long[] markedTotal = new long[1];
        List<Map<String, String>> scopedLedger = readTable(capture.resolve("usage_events.csv"), ledgerRequired,
                report, ledgerScope, "ledger", row -> {
                    if (marker.equals(val(row, "trace_id"))) markedTotal[0]++;
                });
        // Dispatches take the SAME cut as the ledger when the manifest records one, so the two populations agree
        // about what belongs to the run; a ledger cut by id and dispatches cut by an earlier time would not.
        RowScope dispatchScope = seed != null && seed.maxDispatchIdAfterSeed() >= 0
                ? idScope(seed.maxDispatchIdAfterSeed())
                : blank(options.since()) ? ALL : timeScope(options.since(), "dispatched_at");
        List<String> dispatchRequired = new ArrayList<>(DISPATCH_COLUMNS);
        if (seed != null && seed.maxDispatchIdAfterSeed() >= 0) dispatchRequired.add("id");
        List<Map<String, String>> dispatches = readTable(capture.resolve("provider_dispatches.csv"),
                dispatchRequired, report, dispatchScope, "attempt", null);

        List<Map<String, String>> ledger = separateSeed(scopedLedger, marker, seed, markedTotal[0], report);

        report.populations.put("client_requests", (long) clients.size());
        report.populations.put("ledger_rows", (long) ledger.size());
        report.populations.put("provider_attempts", (long) dispatches.size());

        // JOURNALS FIRST. A settlement still in a replica journal is the settlement the database will hold after replay,
        // so it is judged by every rule a committed row is judged by. Until 17 September a pending record was only
        // matched by identity: a served request whose journaled charge was 0 or 99 reconciled. The pending records
        // become rows shaped like the committed ones (marked, so they never count as committed spend) and join the
        // rule checks below; intents stay apart, because an intent is an interrupted settlement, not a settlement.
        JournalState journal = readJournals(capture, ledger, dispatches, report);
        List<Map<String, String>> ledgerWithPending = new ArrayList<>(ledger);
        ledgerWithPending.addAll(journal.pendingRows);
        List<Map<String, String>> dispatchesWithPending = new ArrayList<>(dispatches);
        dispatchesWithPending.addAll(journal.pendingDispatches);

        Map<String, List<Map<String, String>>> ledgerByClientId = index(ledgerWithPending, "client_request_id");
        Map<String, List<Map<String, String>>> committedByRequestId = index(ledger, "request_id");
        Map<String, List<Map<String, String>>> dispatchByRequestId = index(dispatchesWithPending, "request_id");
        Map<String, List<Map<String, String>>> dispatchById = index(dispatchesWithPending, "dispatch_id");

        checkDispatchRules(dispatchesWithPending, report);
        checkLedgerRules(ledgerWithPending, report);
        checkSettlementUniqueness(ledgerWithPending, report);
        checkChargingRelationships(ledgerWithPending, dispatchById, journal, report);
        joinAttemptsToLedger(dispatchesWithPending, committedByRequestId, journal, report);
        joinClientsToLedger(clients, ledger, index(ledger, "client_request_id"),
                row -> dispatchByRequestId.getOrDefault(val(row, "request_id"), List.of()), !clients.isEmpty(),
                journal, options, report);
        checkCohortSettlements(clients, ledgerByClientId, options, report);
        checkReservationManifest(capture, ledger, report);
        readReceipts(capture, dispatchesWithPending, journal, report, options);
        return report;
    }

    // ------------------------------------------------------------------ the reservation manifest (slice S3/S4a, U6)

    /**
     * The reservation manifest's OPERATIONS and their accounting effects, when the capture holds the two tables
     * (the gateways ran with {@code pointsman.budget.manifest.enabled}); absence is noted, never counted as zero.
     * Rules (design 6b, 9c): every ledger row in scope with reservation rows is SETTLED on all of them with exactly
     * one charge each, the charge's micros equal to the row's cost in micros, under the row's own event id; a
     * SETTLED row's settled_micros equal the same; no row of any request is left PREPARED, ADMITTED or UNKNOWN; no
     * OWED or APPLYING operation remains (the drain, or the applier, finished); a PRESERVED operation is a broken rule
     * until a person explains it; a LEGACY row is counted by state (terminal or unresolved), never applied; and the
     * accounting effect - per counter key, the sum of charges equals the sum of the ledger costs of the requests
     * that reserved on it (the same number the counter store is later reconciled against).
     */
    static final List<String> RESERVATION_COLUMNS = List.of("counter_reservation_id", "request_id", "counter_key",
            "generation", "state", "apply_state", "settled_micros");
    static final List<String> CHARGE_COLUMNS = List.of("event_id", "counter_reservation_id", "counter_key",
            "rule_id", "bucket_id", "micros", "generation");

    /** The manifest's per-counter accounting effect, accumulated bucket by bucket and compared once, at the end. */
    static final class ManifestTotals {
        final Map<String, BigDecimal> ledgerByCounter = new LinkedHashMap<>();
        final Map<String, BigDecimal> chargesByCounter = new LinkedHashMap<>();
        long rows;
        long charges;
    }

    static void checkReservationManifest(Path capture, List<Map<String, String>> ledger, Report report) {
        Path rows = capture.resolve("counter_reservation.csv");
        Path charges = capture.resolve("usage_charges.csv");
        if (!manifestDeclare(capture, report)) return;
        List<Map<String, String>> reservations = readTable(rows, RESERVATION_COLUMNS, report);
        List<Map<String, String>> chargeRows = readTable(charges, CHARGE_COLUMNS, report);
        ManifestTotals totals = new ManifestTotals();
        manifestAccumulate(reservations, chargeRows, ledger, report, totals);
        totals.rows = reservations.size();
        totals.charges = chargeRows.size();
        manifestFinalize(report, totals);
    }

    /** False (and the absence noted) when the capture holds no manifest tables. */
    static boolean manifestDeclare(Path capture, Report report) {
        if (!Files.isRegularFile(capture.resolve("counter_reservation.csv")) || !Files.isRegularFile(capture.resolve("usage_charges.csv"))) {
            report.declare("manifest_absent", NOTE);
            report.add("manifest_absent", NOTE, "the capture holds no manifest tables (the flag was off): not counted as zero");
            return false;
        }
        for (String category : new String[] {"manifest_row_undrained", "manifest_settled_without_charge", "manifest_charge_amount_differs",
                "manifest_charge_event_not_request", "manifest_charge_counter_differs", "manifest_charges_duplicated",
                "manifest_settled_micros_differ", "manifest_owed_remaining", "manifest_preserved_operation",
                "manifest_counter_sum_differs", "manifest_apply_state_undocumented", "manifest_release_unconfirmed"}) {
            report.declare(category, VIOLATION);
        }
        report.declare("manifest_legacy_unresolved", UNEXPLAINED);
        report.declare("manifest_legacy_terminal", NOTE);
        report.declare("manifest_applied_operation", NOTE);
        report.declare("manifest_void_operation", NOTE);
        return true;
    }

    /** The per-request manifest rules over one set of rows: complete for every request whose ledger rows,
     *  reservation rows and those reservations' charges are all present (one bounded bucket keyed by request). */
    static void manifestAccumulate(List<Map<String, String>> reservations, List<Map<String, String>> chargeRows,
                                   List<Map<String, String>> ledger, Report report, ManifestTotals totals) {
        Map<String, List<Map<String, String>>> byRequest = index(reservations, "request_id");
        Map<String, List<Map<String, String>>> chargesByRow = index(chargeRows, "counter_reservation_id");
        Map<String, BigDecimal> ledgerByCounter = totals.ledgerByCounter;
        Map<String, BigDecimal> chargesByCounter = totals.chargesByCounter;
        Set<String> documentedApply = Set.of("", "LEGACY_APPLIED", "LEGACY_NONE", "LEGACY_UNKNOWN", "LEGACY_NOT_APPLIED",
                "LEGACY_FENCED", "OWED", "APPLYING", "APPLIED", "PRESERVED", "VOID");
        for (Map<String, String> row : ledger) {
            String requestId = row.get("request_id");
            List<Map<String, String>> rs = byRequest.getOrDefault(requestId, List.of());
            if (rs.isEmpty()) continue;   // a request the engine never manifested (refused before it; documented in 9b)
            long micros = micros(row.get("cost_usd"));
            for (Map<String, String> r : rs) {
                String id = r.get("counter_reservation_id");
                String state = r.get("state");
                String apply = r.getOrDefault("apply_state", "");
                if (!documentedApply.contains(apply)) report.add("manifest_apply_state_undocumented", VIOLATION, id + " apply_state=" + apply);
                if (state.equals("PREPARED") || state.equals("ADMITTED") || state.equals("UNKNOWN")) {
                    report.add("manifest_row_undrained", VIOLATION, id + " state=" + state);
                    continue;
                }
                // v1 qualification gate 2 (25 September 2026): a RELEASED row is the release's intent until its store
                // outcome is recorded; pending or unresolved, its hold may still be on the counter.
                String applyStatus = r.getOrDefault("apply_status", "");
                if (state.equals("RELEASED") && (applyStatus.equals("release_pending") || applyStatus.startsWith("reserve_unresolved:"))) {
                    report.add("manifest_release_unconfirmed", VIOLATION, id + " apply_status=" + applyStatus);
                    continue;
                }
                List<Map<String, String>> cs = chargesByRow.getOrDefault(id, List.of());
                if (state.equals("SETTLED")) {
                    ledgerByCounter.merge(r.get("counter_key"), BigDecimal.valueOf(micros), BigDecimal::add);
                    if (cs.isEmpty()) report.add("manifest_settled_without_charge", VIOLATION, id);
                    if (cs.size() > 1) report.add("manifest_charges_duplicated", VIOLATION, id + " charges=" + cs.size());
                    if (!r.getOrDefault("settled_micros", "").isEmpty() && Long.parseLong(r.get("settled_micros")) != micros) {
                        report.add("manifest_settled_micros_differ", VIOLATION, id + " settled=" + r.get("settled_micros") + " ledger=" + micros);
                    }
                    switch (apply) {
                        case "OWED", "APPLYING" -> report.add("manifest_owed_remaining", VIOLATION, id + " " + apply);
                        case "PRESERVED" -> report.add("manifest_preserved_operation", VIOLATION, id);
                        case "APPLIED" -> report.add("manifest_applied_operation", NOTE, id);
                        case "VOID" -> report.add("manifest_void_operation", NOTE, id);
                        case "LEGACY_APPLIED", "LEGACY_NONE" -> report.add("manifest_legacy_terminal", NOTE, id);
                        case "LEGACY_UNKNOWN", "LEGACY_NOT_APPLIED", "LEGACY_FENCED" -> report.add("manifest_legacy_unresolved", UNEXPLAINED, id + " " + apply);
                        default -> { }
                    }
                }
                for (Map<String, String> c : cs) {
                    long charged = Long.parseLong(c.get("micros"));
                    chargesByCounter.merge(c.get("counter_key"), BigDecimal.valueOf(charged), BigDecimal::add);
                    if (charged != micros) report.add("manifest_charge_amount_differs", VIOLATION, id + " charge=" + charged + " ledger=" + micros);
                    if (!c.get("event_id").equals(requestId)) report.add("manifest_charge_event_not_request", VIOLATION, id + " event=" + c.get("event_id"));
                    if (!c.get("counter_key").equals(r.get("counter_key")) || !c.get("generation").equals(r.get("generation"))) {
                        report.add("manifest_charge_counter_differs", VIOLATION, id);
                    }
                }
            }
        }
    }

    /** The per-counter comparison, made once over the whole run's totals. */
    static void manifestFinalize(Report report, ManifestTotals totals) {
        for (Map.Entry<String, BigDecimal> e : totals.ledgerByCounter.entrySet()) {
            BigDecimal charged = totals.chargesByCounter.getOrDefault(e.getKey(), BigDecimal.ZERO);
            if (charged.compareTo(e.getValue()) != 0) {
                report.add("manifest_counter_sum_differs", VIOLATION, e.getKey() + " charges=" + charged + " ledger=" + e.getValue());
            }
            report.addMoney("manifest_charges_" + e.getKey(), charged.movePointLeft(6));
        }
        report.populations.put("manifest_rows", totals.rows);
        report.populations.put("manifest_charges", totals.charges);
    }

    /** Money to micros, half-up: the gateway's own conversion. */
    static long micros(String costUsd) {
        if (costUsd == null || costUsd.isBlank()) return 0;
        return new BigDecimal(costUsd).movePointRight(6).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
    }

    // ------------------------------------------------------------------ capture artefacts

    /**
     * Defence in depth behind the driver's own capture gate. The driver decides whether teardown may happen; this
     * refuses to reconcile evidence that does not say it was captured completely under one snapshot.
     */
    static void checkCaptureArtifacts(Path capture, Report report) {
        Path manifest = capture.resolve("manifest.txt");
        if (!Files.isRegularFile(manifest)) {
            report.inputProblems.add("capture/manifest.txt is absent - capture completeness cannot be established");
        } else {
            try {
                String snapshot = null;
                String status = null;
                for (String line : Files.readAllLines(manifest)) {
                    String t = line.trim();
                    if (t.startsWith("snapshot:")) snapshot = t.substring("snapshot:".length()).trim();
                    if (t.startsWith("capture status:")) status = t.substring("capture status:".length()).trim();
                }
                if (blank(snapshot) || snapshot.startsWith("NOT EXPORTED")) {
                    report.inputProblems.add("no shared snapshot was exported: the CSVs were independently timed and "
                            + "may disagree across the join (" + orNone(snapshot) + ")");
                }
                if (status == null || !status.equals("COMPLETE")) {
                    report.inputProblems.add("capture status is not COMPLETE: " + orNone(status));
                }
            } catch (IOException e) {
                report.inputProblems.add("capture/manifest.txt is unreadable: " + e);
            }
        }
        Path dump = capture.resolve("pointsman.dump");
        Path sum = capture.resolve("pointsman.dump.sha256");
        try {
            if (!Files.isRegularFile(dump) || Files.size(dump) == 0) {
                report.inputProblems.add("pointsman.dump is absent or empty - the archival snapshot was not retained");
            } else if (!Files.isRegularFile(sum)) {
                report.inputProblems.add("pointsman.dump.sha256 is absent - the dump's integrity cannot be checked");
            } else {
                String recorded = Files.readString(sum).trim().split("\\s+")[0];
                String actual = sha256(dump);
                if (!recorded.equalsIgnoreCase(actual)) {
                    report.inputProblems.add("pointsman.dump does not match its recorded sha256 (" + recorded
                            + " recorded, " + actual + " actual)");
                }
            }
        } catch (Exception e) {
            report.inputProblems.add("the dump could not be verified: " + e);
        }
    }

    static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) digest.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    // ------------------------------------------------------------------ seed provenance

    /** {@code maxDispatchIdAfterSeed} is -1 when the manifest predates dispatch boundaries. */
    record SeedManifest(String marker, long rows, long maxIdAfterSeed, long maxDispatchIdAfterSeed) { }

    /**
     * {@code seed-manifest.txt}, written by the seed itself after it completes: {@code marker=}, {@code rows=},
     * {@code max_id_after_seed=}. Absent means the run carries no seed evidence, not that nothing was seeded.
     */
    static SeedManifest readSeedManifest(Path evidence, Report report) {
        Path file = evidence.resolve("seed-manifest.txt");
        if (!Files.isRegularFile(file)) return null;
        Map<String, String> kv = new LinkedHashMap<>();
        try {
            for (String line : Files.readAllLines(file)) {
                int eq = line.indexOf('=');
                if (eq > 0) kv.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        } catch (IOException e) {
            report.inputProblems.add("seed-manifest.txt is unreadable: " + e);
            return null;
        }
        try {
            return new SeedManifest(kv.getOrDefault("marker", ""), Long.parseLong(kv.get("rows")),
                    Long.parseLong(kv.get("max_id_after_seed")),
                    Long.parseLong(kv.getOrDefault("max_dispatch_id_after_seed", "-1")));
        } catch (Exception e) {
            report.inputProblems.add("seed-manifest.txt is malformed (need marker, rows, max_id_after_seed): " + kv);
            return null;
        }
    }

    private static List<Map<String, String>> separateSeed(List<Map<String, String>> scoped, String marker,
                                                          SeedManifest seed, long markedTotal, Report report) {
        report.declare("seeded_ledger_row", NOTE);
        List<Map<String, String>> run = new ArrayList<>();
        long markedInScope = 0;
        for (Map<String, String> row : scoped) {
            if (!blank(marker) && marker.equals(val(row, "trace_id"))) {
                markedInScope++;
                report.add("seeded_ledger_row", NOTE, val(row, "event_id"));
                report.countIn("ledger_rows_seeded");
                continue;
            }
            run.add(row);
        }
        if (seed != null) {
            if (markedInScope > 0) {
                report.inputProblems.add(markedInScope + " seed-marked rows lie above the manifest's id boundary "
                        + seed.maxIdAfterSeed() + ": the boundary was not taken after seeding completed");
            }
            if (markedTotal != seed.rows()) {
                report.inputProblems.add("the seed manifest declares " + seed.rows() + " rows but the retained ledger "
                        + "carries " + markedTotal + " rows with the seed marker");
            }
        }
        return run;
    }

    // ------------------------------------------------------------------ per-attempt rules (V52 / V53)

    /** Marks a row built from a pending journal record: judged by every rule, counted in no committed total. */
    static final String PENDING = "_pending";
    static boolean pending(Map<String, String> row) { return "yes".equals(row.get(PENDING)); }

    static void checkDispatchRules(List<Map<String, String>> dispatches, Report report) {
        report.declare("unknown_dispatch_carries_usage", VIOLATION);
        report.declare("not_sent_dispatch_carries_response_or_usage", VIOLATION);
        report.declare("dispatch_outcome_not_documented", VIOLATION);
        report.declare("attempt_usage_unresolved", NOTE);
        report.declare("request_with_multiple_attempts", NOTE);

        Map<String, Integer> attemptsPerRequest = new LinkedHashMap<>();
        for (Map<String, String> d : dispatches) {
            String id = val(d, "dispatch_id");
            String outcome = val(d, "outcome");
            attemptsPerRequest.merge(val(d, "request_id"), 1, Integer::sum);
            boolean noUsage = blank(val(d, "prompt_tokens")) && blank(val(d, "completion_tokens"))
                    && blank(val(d, "cost_usd"));
            if (!DISPATCH_OUTCOMES.contains(outcome)) {
                report.add("dispatch_outcome_not_documented", VIOLATION, id + " outcome=" + outcome);
                continue;
            }
            if (outcome.equals("UNKNOWN")) {
                if (!noUsage) report.add("unknown_dispatch_carries_usage", VIOLATION, id);
                // UNKNOWN is UNRESOLVED usage, never zero cost: the provider may still have billed it.
                report.add("attempt_usage_unresolved", NOTE, id + " (may have been billed; requires provider reconciliation)");
            }
            if (outcome.equals("NOT_SENT") && (!noUsage || !blank(val(d, "http_status")))) {
                report.add("not_sent_dispatch_carries_response_or_usage", VIOLATION, id);
            }
            BigDecimal cost = cost(val(d, "cost_usd"), id, report);
            if (pending(d)) continue;   // its cost is journal_deferred_cost, kept apart from committed attempt cost
            if (outcome.equals("OBSERVED")) report.addMoney("attempt_cost_observed", cost);
            else if (outcome.equals("ESTIMATED")) report.addMoney("attempt_cost_estimated", cost);
            else if (outcome.equals("ERROR_RESPONSE")) report.addMoney("attempt_cost_error_response", cost);
        }
        attemptsPerRequest.forEach((requestId, n) -> {
            if (n > 1) report.add("request_with_multiple_attempts", NOTE, requestId + " attempts=" + n);
        });
    }

    // ------------------------------------------------------------------ per-row rules (V48 / UsageRecorder)

    static void checkLedgerRules(List<Map<String, String>> ledger, Report report) {
        report.declare("ledger_origin_not_documented", VIOLATION);
        report.declare("ledger_provenance_not_documented", VIOLATION);
        report.declare("coalesced_row_charged_provider_spend", VIOLATION);
        report.declare("cache_row_names_a_provider_attempt", VIOLATION);
        report.declare("unknown_provenance_row_charged", VIOLATION);
        report.declare("unsettled_row_not_marked_estimated", VIOLATION);
        report.declare("unsettled_row_refunded_to_zero", VIOLATION);
        report.declare("unparseable_cost_value", VIOLATION);

        for (Map<String, String> r : ledger) {
            String key = val(r, "event_id");
            String origin = val(r, "origin");
            String provenance = val(r, "usage_provenance");
            BigDecimal cost = cost(val(r, "cost_usd"), key, report);
            if (!ORIGINS.contains(origin)) report.add("ledger_origin_not_documented", VIOLATION, key + " origin=" + origin);
            if (!PROVENANCES.contains(provenance)) {
                report.add("ledger_provenance_not_documented", VIOLATION, key + " provenance=" + provenance);
            }
            if (origin.equals("COALESCED") && charged(cost)) {
                report.add("coalesced_row_charged_provider_spend", VIOLATION, key + " cost=" + cost);
            }
            if (origin.equals("CACHE") && !blank(val(r, "attempt_id"))) {
                report.add("cache_row_names_a_provider_attempt", VIOLATION, key);
            }
            if (provenance.equals("UNKNOWN") && charged(cost)) {
                report.add("unknown_provenance_row_charged", VIOLATION, key + " cost=" + cost);
            }
            if (val(r, "error_type").equals("settlement_unavailable")) {
                if (!provenance.equals("ESTIMATED")) {
                    report.add("unsettled_row_not_marked_estimated", VIOLATION, key + " provenance=" + provenance);
                }
                if (number(val(r, "total_tokens")) == 0L) {
                    report.add("unsettled_row_refunded_to_zero", VIOLATION, key);
                }
            }
            if (pending(r)) continue;   // judged above; its cost is journal_deferred_cost, not committed spend
            if (blank(val(r, "client_request_id"))) {
                // Charged spend nobody can attribute is kept OUT of the attributed totals and reported on its own;
                // folding it into observed spend is how an unidentified charge becomes invisible.
                report.addMoney("ledger_spend_unidentified", cost);
                continue;
            }
            if (origin.equals("UPSTREAM")) {
                if (provenance.equals("OBSERVED")) report.addMoney("ledger_spend_observed", cost);
                else if (provenance.equals("ESTIMATED")) report.addMoney("ledger_spend_estimated", cost);
                report.countIn("ledger_upstream_rows");
            } else if (origin.equals("COALESCED")) {
                report.countIn("ledger_coalesced_rows");
            } else {
                report.countIn("ledger_cache_rows");
            }
        }
    }

    /** Two settlements of ONE physical attempt (UPSTREAM only - a COALESCED follower names its leader's attempt by
     *  design), and two ledger rows for one client request. */
    private static void checkSettlementUniqueness(List<Map<String, String>> ledger, Report report) {
        report.declare("duplicate_settlement", VIOLATION);
        report.declare("duplicate_ledger_row_for_one_client_request", VIOLATION);
        report.declare("attempt_referenced_by_several_rows", NOTE);
        checkSettlementUniquenessByAttempt(ledger, report);
        checkSettlementUniquenessByClient(ledger, report);
    }

    /** The attempt-keyed half: every row naming one attempt must be in {@code ledger} (a bounded bucket keyed by
     *  attempt_id holds them all). */
    static void checkSettlementUniquenessByAttempt(List<Map<String, String>> ledger, Report report) {
        report.declare("duplicate_settlement", VIOLATION);
        report.declare("attempt_referenced_by_several_rows", NOTE);
        Map<String, List<String>> upstreamByAttempt = new LinkedHashMap<>();
        Map<String, List<String>> anyRowByAttempt = new LinkedHashMap<>();
        for (Map<String, String> r : ledger) {
            String attempt = val(r, "attempt_id");
            String event = val(r, "event_id");
            if (!blank(attempt)) {
                anyRowByAttempt.computeIfAbsent(attempt, k -> new ArrayList<>()).add(event);
                if (val(r, "origin").equals("UPSTREAM")) {
                    upstreamByAttempt.computeIfAbsent(attempt, k -> new ArrayList<>()).add(event);
                }
            }
        }
        upstreamByAttempt.forEach((attempt, events) -> {
            if (events.size() > 1) report.add("duplicate_settlement", VIOLATION, attempt + " settled by " + events);
        });
        anyRowByAttempt.forEach((attempt, events) -> {
            if (events.size() > 1 && upstreamByAttempt.getOrDefault(attempt, List.of()).size() <= 1) {
                report.add("attempt_referenced_by_several_rows", NOTE,
                        attempt + " referenced by " + events + " (coalesced delivery, settled once)");
            }
        });
    }

    /** The client-keyed half: every row of one client request must be in {@code ledger}. */
    static void checkSettlementUniquenessByClient(List<Map<String, String>> ledger, Report report) {
        report.declare("duplicate_ledger_row_for_one_client_request", VIOLATION);
        Map<String, List<String>> rowsByClientId = new LinkedHashMap<>();
        for (Map<String, String> r : ledger) {
            String clientId = val(r, "client_request_id");
            if (!blank(clientId)) rowsByClientId.computeIfAbsent(clientId, k -> new ArrayList<>()).add(val(r, "event_id"));
        }
        rowsByClientId.forEach((clientId, events) -> {
            if (events.size() > 1) {
                report.add("duplicate_ledger_row_for_one_client_request", VIOLATION, clientId + " -> " + events);
            }
        });
    }

    // ------------------------------------------------------------------ the charging relationship per attempt

    /**
     * What a settlement must agree with, attempt by attempt. Aggregate equality is deliberately NOT asserted: retries,
     * failed hops and cancellations make request totals and attempt totals legitimately differ. But the attempt a row
     * names is the attempt it settles, and for that pair the documented rules are concrete:
     * <ul>
     *   <li>OBSERVED row settling an OBSERVED attempt, or ESTIMATED settling ESTIMATED: the same cost.</li>
     *   <li>No charge for an attempt proven NOT_SENT - it never left the gateway.</li>
     *   <li>No OBSERVED charge for an UNKNOWN attempt - nothing was observed; an unsettled stream is ESTIMATED.</li>
     *   <li>An UPSTREAM row names an attempt of its OWN request.</li>
     * </ul>
     */
    static void checkChargingRelationships(List<Map<String, String>> ledger,
                                                   Map<String, List<Map<String, String>>> dispatchById,
                                                   JournalState journal, Report report) {
        report.declare("settled_cost_differs_from_attempt", VIOLATION);
        report.declare("charged_for_not_sent_attempt", VIOLATION);
        report.declare("observed_charge_for_unobserved_attempt", VIOLATION);
        report.declare("settlement_names_another_requests_attempt", VIOLATION);
        report.declare("ledger_row_names_unknown_attempt", UNEXPLAINED);
        report.declare("ledger_row_attempt_deferred", NOTE);
        report.declare("ledger_row_attempt_interrupted", NOTE);

        for (Map<String, String> r : ledger) {
            if (!val(r, "origin").equals("UPSTREAM")) continue;
            String attempt = val(r, "attempt_id");
            if (blank(attempt)) continue;
            String key = val(r, "event_id");
            List<Map<String, String>> found = dispatchById.get(attempt);
            if (found == null || found.isEmpty()) {
                if (journal.intentDispatchIds.contains(attempt)) {
                    report.add("ledger_row_attempt_interrupted", NOTE, key + " attempt=" + attempt
                            + " (only a dispatch intent in a journal; the send recovers as UNKNOWN)");
                } else {
                    report.add("ledger_row_names_unknown_attempt", UNEXPLAINED, key + " attempt=" + attempt);
                }
                continue;
            }
            Map<String, String> d = found.get(0);
            if (pending(d)) {
                // Deferred, and STILL compared below: the record is what the dispatch row will say after replay.
                report.add("ledger_row_attempt_deferred", NOTE, key + " attempt=" + attempt + " (dispatch record in journal)");
            }
            String rowRequest = val(r, "request_id");
            if (!blank(rowRequest) && !rowRequest.equals(val(d, "request_id"))) {
                report.add("settlement_names_another_requests_attempt", VIOLATION,
                        key + " request=" + rowRequest + " attempt=" + attempt + " belongs to " + val(d, "request_id"));
            }
            String outcome = val(d, "outcome");
            String provenance = val(r, "usage_provenance");
            BigDecimal rowCost = cost(val(r, "cost_usd"), key, report);
            BigDecimal attemptCost = cost(val(d, "cost_usd"), attempt, report);
            if (outcome.equals("NOT_SENT") && charged(rowCost)) {
                report.add("charged_for_not_sent_attempt", VIOLATION, key + " attempt=" + attempt + " cost=" + rowCost);
            }
            if (outcome.equals("UNKNOWN") && provenance.equals("OBSERVED") && charged(rowCost)) {
                report.add("observed_charge_for_unobserved_attempt", VIOLATION,
                        key + " attempt=" + attempt + " cost=" + rowCost);
            }
            if (provenance.equals(outcome) && (outcome.equals("OBSERVED") || outcome.equals("ESTIMATED"))) {
                BigDecimal a = rowCost == null ? BigDecimal.ZERO : rowCost;
                BigDecimal b = attemptCost == null ? BigDecimal.ZERO : attemptCost;
                if (a.compareTo(b) != 0) {
                    report.add("settled_cost_differs_from_attempt", VIOLATION,
                            key + " attempt=" + attempt + " " + outcome + " ledger=" + a.toPlainString()
                                    + " attempt=" + b.toPlainString());
                } else {
                    report.countIn("settled_pairs_matching");
                }
            }
        }
    }

    // ------------------------------------------------------------------ the joins

    static void joinAttemptsToLedger(List<Map<String, String>> dispatches,
                                             Map<String, List<Map<String, String>>> ledgerByRequestId,
                                             JournalState journal, Report report) {
        report.declare("attempt_without_settlement", VIOLATION);
        report.declare("attempt_settlement_deferred", NOTE);
        report.declare("attempt_settlement_interrupted", NOTE);

        for (Map<String, String> d : dispatches) {
            String requestId = val(d, "request_id");
            String outcome = val(d, "outcome");
            if (!REACHED_OR_MAY_HAVE.contains(outcome)) continue;   // NOT_SENT owes the ledger nothing
            if (ledgerByRequestId.containsKey(requestId)) continue;
            // The REQUEST has no row. Not "every attempt needs a row" - retries share one - but a request that
            // dispatched always writes one: a success row, a failure row, or an unsettled-stream row.
            if (journal.pendingRequestIds.contains(requestId)) {
                report.add("attempt_settlement_deferred", NOTE, val(d, "dispatch_id") + " request=" + requestId
                        + " (request settlement durably in a replica journal)");
            } else if (journal.intentRequestIds.contains(requestId)) {
                report.add("attempt_settlement_interrupted", NOTE, val(d, "dispatch_id") + " request=" + requestId
                        + " (only a request intent in a journal; recovers as one 503 accounting_interrupted row)");
            } else {
                report.add("attempt_without_settlement", VIOLATION, val(d, "dispatch_id") + " request=" + requestId
                        + " outcome=" + outcome + " cost=" + orNone(val(d, "cost_usd"))
                        + " (no ledger row and no pending journal record)");
            }
        }
    }

    /** {@code dispatchesOfRow}: the dispatches (pending included) of a ledger row's request - an index lookup in
     *  memory, the row's own annotation in a bounded bucket. {@code anyClients}: whether the RUN has client outcomes
     *  at all (a bucket's own client list may be empty while the run's is not). */
    static void joinClientsToLedger(List<Map<String, String>> clients, List<Map<String, String>> ledger,
                                    Map<String, List<Map<String, String>>> ledgerByClientId,
                                    java.util.function.Function<Map<String, String>, List<Map<String, String>>> dispatchesOfRow,
                                    boolean anyClients, JournalState journal, Options options, Report report) {
        report.declare("served_request_without_settlement", VIOLATION);
        report.declare("client_request_without_settlement", UNEXPLAINED);
        report.declare("refused_before_admission", NOTE);
        report.declare("client_settlement_deferred", NOTE);
        report.declare("client_settlement_interrupted", NOTE);
        report.declare("client_id_not_echoed", UNEXPLAINED);
        report.declare("client_id_not_echoed_no_response", NOTE);
        report.declare("ledger_row_with_no_client_request", UNEXPLAINED);
        report.declare("unidentified_ledger_row", UNEXPLAINED);
        report.declare("abandoned_client_with_charged_attempt", NOTE);
        report.declare("sync_cancel_aborted_before_gateway_work", NOTE);

        Set<String> clientIds = new LinkedHashSet<>();
        for (Map<String, String> c : clients) clientIds.add(val(c, "client_request_id"));

        for (Map<String, String> c : clients) {
            String id = val(c, "client_request_id");
            String status = val(c, "http_status");
            String code = val(c, "error_code");
            if (!val(c, "id_echoed").equals("yes")) {
                // A response always carries the echo (the correlation filter runs first, shed responses included),
                // so a missing echo on a response is a broken join key. With no response there was nothing to echo.
                if (status.equals("-1")) report.add("client_id_not_echoed_no_response", NOTE, id);
                else report.add("client_id_not_echoed", UNEXPLAINED, id + " status=" + status);
            }
            List<Map<String, String>> rows = ledgerByClientId.get(id);
            if (rows == null || rows.isEmpty()) {
                if (journal.pendingClientIds.contains(id)) {
                    report.add("client_settlement_deferred", NOTE, id + " status=" + status);
                } else if (journal.intentClientIds.contains(id)) {
                    report.add("client_settlement_interrupted", NOTE, id + " status=" + status
                            + " (only a request intent survives; recovers as one 503 accounting_interrupted row)");
                } else if (status.startsWith("2")) {
                    report.add("served_request_without_settlement", VIOLATION,
                            id + " status=" + status + " (served, with no ledger row and no pending journal record)");
                } else if (status.equals("503") && options.preAdmissionCodes().contains(code)) {
                    report.add("refused_before_admission", NOTE, id + " error=" + code);
                } else if (status.equals("-1") && val(c, "cohort").equals(MixedWorkload.Cohort.SYNC_CANCEL.code)
                        && val(c, "cancelled").equals("yes") && journal.expectedReplicas > 0 && journal.replicasRead == journal.expectedReplicas) {
                    // The client aborted before any response, and neither the ledger nor either journal holds anything
                    // for it. An admitted request leaves one or the other, so the gateway did no work for this one.
                    report.add("sync_cancel_aborted_before_gateway_work", NOTE, id);
                } else {
                    report.add("client_request_without_settlement", UNEXPLAINED,
                            id + " status=" + status + " error=" + orNone(code));
                }
                continue;
            }
            if (status.equals("-1")) {
                for (Map<String, String> row : rows) {
                    boolean rowCharged = charged(cost(val(row, "cost_usd"), val(row, "event_id"), report));
                    boolean attemptCharged = false;
                    for (Map<String, String> d : dispatchesOfRow.apply(row)) {
                        if (charged(cost(val(d, "cost_usd"), val(d, "dispatch_id"), report))) attemptCharged = true;
                    }
                    if (rowCharged || attemptCharged) {
                        report.add("abandoned_client_with_charged_attempt", NOTE,
                                id + " event=" + val(row, "event_id") + " provenance=" + val(row, "usage_provenance")
                                        + " error_type=" + orNone(val(row, "error_type")));
                    }
                }
            }
        }

        for (Map<String, String> r : ledger) {
            String clientId = val(r, "client_request_id");
            if (blank(clientId)) {
                // No explicit seed evidence names this row, and nothing else identifies it. It stays unknown.
                report.add("unidentified_ledger_row", UNEXPLAINED, val(r, "event_id") + " cost=" + orNone(val(r, "cost_usd"))
                        + " provenance=" + orNone(val(r, "usage_provenance")));
            } else if (anyClients && !clientIds.contains(clientId)) {
                report.add("ledger_row_with_no_client_request", UNEXPLAINED, val(r, "event_id") + " client=" + clientId);
            }
        }
    }

    // ------------------------------------------------------------------ mixed-workload cohorts

    /**
     * EACH COHORT SETTLED THE WAY THE GATEWAY DOCUMENTS IT - judged from what the CLIENT observed, not from what the
     * cohort was configured to do. Applies only to outcomes carrying a mixed-workload cohort code; the settlement
     * rules come from the gateway source (ChatCompletionsController, ExecutionResult, UsageRecorder) and CHANGELOG:
     *
     * <ul>
     *   <li>a response the client saw as a cache hit settles as a CACHE row charged nothing;</li>
     *   <li>a completed non-streaming call, or a stream read to [DONE] (the stub's last chunk carries usage),
     *       settles UPSTREAM with OBSERVED usage - or as a COALESCED follower of an identical in-flight call;</li>
     *   <li>a stream the client left after its first chunk settles ESTIMATED (partial answer, no usage) or, when the
     *       usage chunk had already been read upstream, OBSERVED;</li>
     *   <li>a non-streaming call the client aborted keeps running and settles OBSERVED, once - unless the gateway had
 *       already refused it, in which case its one row is the uncharged refusal.</li>
     * </ul>
     *
     * A settlement outside its cohort's documented outcomes is a VIOLATION; one the rules do not cover at all is
     * UNEXPLAINED. Requests with no row, or several, are judged by the uniqueness and settlement checks already.
     */
    static void checkCohortSettlements(List<Map<String, String>> clients,
                                               Map<String, List<Map<String, String>>> ledgerByClientId,
                                               Options options, Report report) {
        if (clients.isEmpty() || !clients.get(0).containsKey("cohort")) return;
        report.declare("cache_hit_not_settled_as_free_cache_row", VIOLATION);
        report.declare("cache_row_without_client_hit", VIOLATION);
        report.declare("completed_call_not_observed", VIOLATION);
        report.declare("observed_call_cost_unexpected", VIOLATION);
        report.declare("stream_without_terminator", UNEXPLAINED);
        report.declare("stream_cancel_unexpected_settlement", UNEXPLAINED);
        report.declare("sync_cancel_unexpected_settlement", UNEXPLAINED);
        report.declare("coalesced_follower", NOTE);
        report.declare("stream_cancel_settled_estimated", NOTE);
        report.declare("stream_cancel_completed_before_disconnect", NOTE);
        report.declare("sync_cancel_settled_observed", NOTE);
        report.declare("sync_cancel_refused_uncharged", NOTE);
        report.declare("cache_row_for_cancelled_client", NOTE);

        for (Map<String, String> c : clients) {
            MixedWorkload.Cohort cohort = MixedWorkload.Cohort.ofCode(val(c, "cohort"));
            if (cohort == null) continue;
            report.countIn("cohort_" + cohort.code + "_requests");
            String id = val(c, "client_request_id");
            List<Map<String, String>> rows = ledgerByClientId.get(id);
            if (rows == null || rows.size() != 1) continue;
            Map<String, String> row = rows.get(0);
            String status = val(c, "http_status");
            String origin = val(row, "origin");
            String provenance = val(row, "usage_provenance");
            BigDecimal cost = cost(val(row, "cost_usd"), val(row, "event_id"), report);
            String key = id + " event=" + val(row, "event_id") + " origin=" + origin + " provenance=" + provenance
                    + " cost=" + orNone(val(row, "cost_usd"));
            boolean clientHit = val(c, "cache_header").startsWith("HIT");
            boolean cancelled = val(c, "cancelled").equals("yes");

            if (clientHit) {
                if (!origin.equals("CACHE") || charged(cost)) {
                    report.add("cache_hit_not_settled_as_free_cache_row", VIOLATION, key + " x_cache=" + val(c, "cache_header"));
                }
                continue;
            }
            if (origin.equals("CACHE")) {
                // A client that CANCELLED never read a response header, so it cannot report a cache hit - while the
                // gateway may already have served it from cache and written the (free) row for it. Judging that as
                // "a cache row nobody hit" mistakes a race for a defect. What must still hold is the invariant this
                // category exists to protect: a cache row is FREE. Found by the 19 September ingress run, where one
                // cancelled request in 81,004 lost this race.
                if (cancelled) {
                    if (charged(cost)) {
                        report.add("cache_hit_not_settled_as_free_cache_row", VIOLATION, key + " (cancelled client)");
                    } else {
                        report.add("cache_row_for_cancelled_client", NOTE, key);
                    }
                    continue;
                }
                report.add("cache_row_without_client_hit", VIOLATION, key + " x_cache=" + val(c, "cache_header"));
                continue;
            }
            switch (cohort) {
                case SSE_CANCEL -> {
                    if (!cancelled) {
                        expectCompleted(c, cohort, row, cost, key, options, report);
                    } else if (origin.equals("UPSTREAM") && provenance.equals("ESTIMATED") && charged(cost)) {
                        report.add("stream_cancel_settled_estimated", NOTE, key);
                    } else if (origin.equals("UPSTREAM") && provenance.equals("OBSERVED")) {
                        report.add("stream_cancel_completed_before_disconnect", NOTE, key);
                        expectCallCost(cost, key, options, report);
                    } else {
                        report.add("stream_cancel_unexpected_settlement", UNEXPLAINED, key);
                    }
                }
                case SYNC_CANCEL -> {
                    if (!cancelled) {
                        expectCompleted(c, cohort, row, cost, key, options, report);
                    } else if (origin.equals("UPSTREAM") && provenance.equals("OBSERVED")
                            && val(row, "status").equals("200")) {
                        report.add("sync_cancel_settled_observed", NOTE, key);
                        expectCallCost(cost, key, options, report);
                    } else if (!val(row, "status").equals("200") && !charged(cost)) {
                        // Refused or failed before the provider answered; the client left before reading it. The
                        // gateway's one request row for a refusal is uncharged, whatever the caller did next.
                        report.add("sync_cancel_refused_uncharged", NOTE, key + " status=" + val(row, "status")
                                + " error_type=" + orNone(val(row, "error_type")));
                    } else {
                        report.add("sync_cancel_unexpected_settlement", UNEXPLAINED, key + " status=" + val(row, "status")
                                + " error_type=" + orNone(val(row, "error_type")));
                    }
                }
                default -> {
                    if (!status.equals("200")) continue;   // refusals and failures are judged by the settlement checks
                    expectCompleted(c, cohort, row, cost, key, options, report);
                }
            }
        }
    }

    private static void expectCompleted(Map<String, String> c, MixedWorkload.Cohort cohort, Map<String, String> row,
                                        BigDecimal cost, String key, Options options, Report report) {
        if (!val(c, "http_status").equals("200")) return;
        if (cohort.streaming() && !val(c, "stream_done").equals("yes")) {
            report.add("stream_without_terminator", UNEXPLAINED, key + " chunks=" + orNone(val(c, "stream_chunks")));
            return;
        }
        String origin = val(row, "origin");
        if (origin.equals("COALESCED")) {
            report.add("coalesced_follower", NOTE, key);
            return;
        }
        if (!origin.equals("UPSTREAM") || !val(row, "usage_provenance").equals("OBSERVED")) {
            report.add("completed_call_not_observed", VIOLATION, key + " cohort=" + cohort.code);
            return;
        }
        expectCallCost(cost, key, options, report);
    }

    private static void expectCallCost(BigDecimal cost, String key, Options options, Report report) {
        if (options.expectedCallCost() == null) return;
        if (cost == null || cost.compareTo(options.expectedCallCost()) != 0) {
            report.add("observed_call_cost_unexpected", VIOLATION,
                    key + " expected=" + options.expectedCallCost().toPlainString());
        }
    }

    // ------------------------------------------------------------------ journals: contents, not filenames

    /** What the replica journals still held at capture: settlements durably written and not yet delivered, and
     *  intents - sends and requests whose settlement never became durable - kept apart from them. */
    static final class JournalState {
        /** Identities of pending SETTLEMENTS (request rows and dispatch rows the database will hold after replay). */
        final Set<String> pendingRequestIds = new HashSet<>();
        final Set<String> pendingClientIds = new HashSet<>();
        final Set<String> pendingDispatchIds = new HashSet<>();
        /** Identities of INTENTS: recover as one 503 accounting_interrupted row and an UNKNOWN send, never a charge. */
        final Set<String> intentRequestIds = new HashSet<>();
        final Set<String> intentClientIds = new HashSet<>();
        final Set<String> intentDispatchIds = new HashSet<>();
        /** The pending settlements as rows shaped like their committed counterparts, one per identity, marked PENDING. */
        final List<Map<String, String>> pendingRows = new ArrayList<>();
        final List<Map<String, String>> pendingDispatches = new ArrayList<>();
        /** Every declared replica journal must be read before absence can explain an early cancellation. */
        int expectedReplicas;
        int replicasRead;
    }

    /** Journal field -> the column its committed counterpart carries. The fields compared are the immutable ones:
     *  identity, provenance, usage and charge. cacheHit is not compared (psql renders booleans differently). */
    static final String[][] REQUEST_FIELDS = {
            {"eventId", "event_id"}, {"requestId", "request_id"}, {"clientRequestId", "client_request_id"},
            {"attemptId", "attempt_id"}, {"origin", "origin"}, {"usageProvenance", "usage_provenance"},
            {"status", "status"}, {"errorType", "error_type"}, {"costUsd", "cost_usd"}, {"totalTokens", "total_tokens"},
            {"cacheHit", "cache_hit"}};
    static final String[][] DISPATCH_FIELDS = {
            {"dispatchId", "dispatch_id"}, {"requestId", "request_id"}, {"sequenceNo", "sequence_no"},
            {"outcome", "outcome"}, {"httpStatus", "http_status"}, {"promptTokens", "prompt_tokens"},
            {"completionTokens", "completion_tokens"}, {"costUsd", "cost_usd"}, {"usageProvenance", "usage_provenance"}};
    static final Set<String> NOT_COMPARED = Set.of("cache_hit");

    private static JournalState readJournals(Path capture, List<Map<String, String>> ledger,
                                             List<Map<String, String>> dispatches, Report report) {
        Set<String> requestIds = values(ledger, "request_id");
        requestIds.addAll(values(dispatches, "request_id"));
        return readJournals(capture, index(ledger, "event_id"), index(dispatches, "dispatch_id"), requestIds, report);
    }

    /** The lookups need only answer for the identities the journal records name: the bounded engine passes maps
     *  restricted to exactly those (fetched by one streaming pass), the in-memory path passes full indexes. */
    static JournalState readJournals(Path capture, Map<String, List<Map<String, String>>> committedByEvent,
                                     Map<String, List<Map<String, String>>> committedByDispatch, Set<String> requestIds,
                                     Report report) {
        report.declare("journal_pending_record", NOTE);
        report.declare("deferred_dispatch_settlement", NOTE);
        report.declare("deferred_request_settlement", NOTE);
        report.declare("journal_record_already_committed", NOTE);
        report.declare("journal_record_conflicts_with_committed_row", VIOLATION);
        report.declare("journal_record_repeated", NOTE);
        report.declare("journal_records_conflict", VIOLATION);
        report.declare("journal_unsettled_intent", NOTE);
        report.declare("journal_record_unmatched", UNEXPLAINED);
        report.declare("journal_record_unreadable", UNEXPLAINED);
        report.declare("journal_contents_not_captured", UNEXPLAINED);
        report.declare("journal_not_captured", NOTE);

        JournalState state = new JournalState();
        Map<String, Map<String, String>> pendingByEvent = new LinkedHashMap<>();
        Map<String, Map<String, String>> pendingByDispatch = new LinkedHashMap<>();

        List<String> replicas = expectedJournalReplicas(capture, report);
        state.expectedReplicas = replicas.size();
        boolean explicit = Files.exists(capture.resolve("journal-replicas.txt"));
        for (String replica : replicas) {
            Path copied = capture.resolve("journal-" + replica);
            if (Files.isDirectory(copied)) {
                if (readJournalContents(copied, replica, committedByEvent, committedByDispatch, requestIds,
                        pendingByEvent, pendingByDispatch, state, report)) {
                    state.replicasRead++;
                } else if (explicit) {
                    report.inputProblems.add("required journal-" + replica + " could not be read");
                }
                continue;
            }
            if (explicit) report.inputProblems.add("required journal-" + replica + " contents absent");
            List<String> names = manifestNames(capture, replica);
            if (names == null) {
                report.add("journal_not_captured", NOTE,
                        "journal-" + replica + " (absent or unreadable - NOT a count of zero pending records)");
                continue;
            }
            for (String name : names) {
                if (isRecord(name)) report.add("journal_pending_record", NOTE, "journal-" + replica + "/" + name);
            }
            report.add("journal_contents_not_captured", UNEXPLAINED,
                    "journal-" + replica + " kept only a manifest; settlement state cannot be established from"
                            + " filenames alone");
        }
        report.populations.put("journal_pending_settlements", (long) state.pendingRows.size());
        report.populations.put("journal_pending_dispatches", (long) state.pendingDispatches.size());
        report.populations.put("journal_intents", (long) (state.intentRequestIds.size() + state.intentDispatchIds.size()));
        return state;
    }

    /** Old captures retain the two-replica contract; new profiles declare required journals explicitly. */
    private static List<String> expectedJournalReplicas(Path capture, Report report) {
        Path declaration = capture.resolve("journal-replicas.txt");
        if (!Files.exists(declaration)) {
            try {
                Path manifest = capture.resolve("manifest.txt");
                if (Files.exists(manifest) && Files.readString(manifest).contains("required journal replicas:")) {
                    report.inputProblems.add("required journal-replicas.txt declaration missing");
                    return List.of();
                }
            } catch (IOException e) {
                report.inputProblems.add("journal capture manifest unreadable: " + e);
                return List.of();
            }
            return List.of("8080", "8081");
        }
        try {
            List<String> replicas = Files.readAllLines(declaration);
            if (replicas.isEmpty() || new HashSet<>(replicas).size() != replicas.size()
                    || replicas.stream().anyMatch(r -> !r.matches("[1-9][0-9]{0,4}")
                        || Integer.parseInt(r) > 65535)) {
                report.inputProblems.add("journal-replicas.txt must name distinct valid ports, one per line");
                return List.of();
            }
            // A declaration must not hide a retained journal from another replica.
            try (var paths = Files.list(capture)) {
                for (Path path : paths.toList()) {
                    String name = path.getFileName().toString();
                    if (Files.isDirectory(path) && name.startsWith("journal-")
                            && !replicas.contains(name.substring("journal-".length()))) {
                        report.inputProblems.add("undeclared journal directory: " + name);
                    }
                }
            }
            return replicas;
        } catch (IOException e) {
            report.inputProblems.add("journal-replicas.txt unreadable: " + e);
            return List.of();
        }
    }

    private static boolean readJournalContents(Path dir, String replica,
                                               Map<String, List<Map<String, String>>> committedByEvent,
                                               Map<String, List<Map<String, String>>> committedByDispatch,
                                               Set<String> requestIds,
                                               Map<String, Map<String, String>> pendingByEvent,
                                               Map<String, Map<String, String>> pendingByDispatch,
                                               JournalState state, Report report) {
        List<Path> files;
        try {
            files = journalFiles(dir);
        } catch (IOException e) {
            report.inputProblems.add("journal-" + replica + " namespace unreadable: " + e);
            return false;
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            String where = "journal-" + replica + "/" + dir.relativize(file);
            if (name.endsWith(".unreadable") || file.getParent().getFileName().toString().equals("q")) {
                report.add("journal_record_unreadable", UNEXPLAINED, where + " (quarantine evidence retained)");
                continue;
            }
            if (!isRecord(name)) continue;                       // journal.lock, *.tmp
            report.add("journal_pending_record", NOTE, where);

            JsonNode record;
            try {
                record = SoakScenario.JSON.readTree(Files.readAllBytes(file));
            } catch (Exception e) {
                report.add("journal_record_unreadable", UNEXPLAINED, where + ": " + e.getClass().getSimpleName());
                continue;
            }
            boolean dispatchRecord = name.endsWith(".dispatch.json") || name.endsWith(".dispatch.intent");
            boolean intent = name.endsWith(".intent");

            if (dispatchRecord) {
                Map<String, String> row = rowOf(record, DISPATCH_FIELDS);
                String dispatchId = val(row, "dispatch_id");
                if (blank(dispatchId)) dispatchId = segmentAfterFirstDot(name);
                row.put("dispatch_id", dispatchId);
                if (intent) {
                    state.intentDispatchIds.add(dispatchId);
                    report.add("journal_unsettled_intent", NOTE, where + " dispatch=" + dispatchId
                            + " (unresolved; recovers as UNKNOWN)");
                } else if (committedByDispatch.containsKey(dispatchId)) {
                    // Committed and awaiting unlink is the crash window, NOT duplicate billing - provided the record
                    // and the row agree. A matching id with disagreeing content is a settlement that changed in flight.
                    List<String> differences = differences(row, committedByDispatch.get(dispatchId).get(0), DISPATCH_FIELDS, report);
                    if (differences.isEmpty()) {
                        report.add("journal_record_already_committed", NOTE, where + " dispatch=" + dispatchId
                                + " (committed and awaiting unlink - NOT duplicate billing)");
                    } else {
                        report.add("journal_record_conflicts_with_committed_row", VIOLATION, where + " dispatch="
                                + dispatchId + " differs from the committed dispatch on " + differences);
                    }
                } else if (pendingByDispatch.containsKey(dispatchId)) {
                    List<String> differences = differences(row, pendingByDispatch.get(dispatchId), DISPATCH_FIELDS, report);
                    if (differences.isEmpty()) {
                        report.add("journal_record_repeated", NOTE, where + " dispatch=" + dispatchId
                                + " (an identical copy is already pending in another journal; replay is idempotent)");
                    } else {
                        report.add("journal_records_conflict", VIOLATION, where + " dispatch=" + dispatchId
                                + " disagrees with the copy pending in another journal on " + differences);
                    }
                } else {
                    row.put(PENDING, "yes");
                    pendingByDispatch.put(dispatchId, row);
                    state.pendingDispatches.add(row);
                    state.pendingDispatchIds.add(dispatchId);
                    report.add("deferred_dispatch_settlement", NOTE, where + " dispatch=" + dispatchId
                            + " cost=" + orNone(val(row, "cost_usd")));
                    report.addMoney("journal_deferred_cost", cost(val(row, "cost_usd"), where, report));
                }
                continue;
            }

            // REQUEST-IDENTITY ALIASING: UsageEvent.journalIdentity(UUID) assigns eventId from the REQUEST id, so
            // event_id == request_id for request-carrying rows, in this file and in the usage_events column alike.
            // Matching eventId against usage_events.event_id therefore separates committed from deferred.
            Map<String, String> row = rowOf(record, REQUEST_FIELDS);
            String eventId = val(row, "event_id");
            String requestId = val(row, "request_id");
            String clientId = val(row, "client_request_id");
            if (intent) {
                String alias = blank(requestId) ? stripSuffix(name) : "";
                if (!blank(requestId)) state.intentRequestIds.add(requestId);
                if (!blank(alias)) state.intentRequestIds.add(alias);
                if (!blank(clientId)) state.intentClientIds.add(clientId);
                String attempt = val(row, "attempt_id");
                if (!blank(attempt)) state.intentDispatchIds.add(attempt);
                report.add("journal_unsettled_intent", NOTE, where
                        + " (request intent; recovers as one 503 accounting_interrupted row)");
            } else if (!blank(eventId) && committedByEvent.containsKey(eventId)) {
                List<String> differences = differences(row, committedByEvent.get(eventId).get(0), REQUEST_FIELDS, report);
                if (differences.isEmpty()) {
                    report.add("journal_record_already_committed", NOTE, where + " event=" + eventId
                            + " (committed and awaiting unlink - NOT duplicate billing)");
                } else {
                    report.add("journal_record_conflicts_with_committed_row", VIOLATION, where + " event=" + eventId
                            + " differs from the committed row on " + differences);
                }
            } else if (!blank(eventId) && pendingByEvent.containsKey(eventId)) {
                List<String> differences = differences(row, pendingByEvent.get(eventId), REQUEST_FIELDS, report);
                if (differences.isEmpty()) {
                    report.add("journal_record_repeated", NOTE, where + " event=" + eventId
                            + " (an identical copy is already pending in another journal; replay is idempotent)");
                } else {
                    report.add("journal_records_conflict", VIOLATION, where + " event=" + eventId
                            + " disagrees with the copy pending in another journal on " + differences);
                }
            } else if (!blank(eventId) || !blank(requestId)) {
                if (blank(eventId)) row.put("event_id", requestId);   // the aliasing above, for a record without the field
                row.put(PENDING, "yes");
                pendingByEvent.put(val(row, "event_id"), row);
                state.pendingRows.add(row);
                if (!blank(requestId)) state.pendingRequestIds.add(requestId);
                if (!blank(eventId)) state.pendingRequestIds.add(eventId);
                if (!blank(clientId)) state.pendingClientIds.add(clientId);
                report.add("deferred_request_settlement", NOTE, where + " event=" + orNone(eventId)
                        + " cost=" + orNone(val(row, "cost_usd")));
                report.addMoney("journal_deferred_cost", cost(val(row, "cost_usd"), where, report));
            } else if (!requestIds.contains(stripSuffix(name)) && !committedByDispatch.containsKey(stripSuffix(name))) {
                report.add("journal_record_unmatched", UNEXPLAINED,
                        where + " (carries no identity matching the retained evidence)");
            }
        }
        return true;
    }

    /** A journal record as a row: every mapped field, blank where the record has none or null. */
    private static Map<String, String> rowOf(JsonNode record, String[][] fields) {
        Map<String, String> row = new LinkedHashMap<>();
        for (String[] f : fields) row.put(f[1], text(record, f[0]));
        return row;
    }

    /** The columns on which a record and its counterpart disagree. Only fields the record carries are compared; the
     *  charge is compared as a number, everything else as text. */
    private static List<String> differences(Map<String, String> record, Map<String, String> other, String[][] fields,
                                            Report report) {
        List<String> differing = new ArrayList<>();
        for (String[] f : fields) {
            String column = f[1];
            if (NOT_COMPARED.contains(column)) continue;
            String mine = val(record, column);
            if (blank(mine)) continue;
            String theirs = val(other, column);
            boolean same;
            if (column.equals("cost_usd")) {
                BigDecimal a = cost(mine, column, report);
                BigDecimal b = cost(theirs, column, report);
                same = a != null && b != null && a.compareTo(b) == 0;
            } else {
                same = mine.equals(theirs);
            }
            if (!same) differing.add(column + " record=" + mine + " committed=" + orNone(theirs));
        }
        return differing;
    }

    private static boolean isRecord(String name) {
        return name.endsWith(".json") || name.endsWith(".intent") || name.endsWith(".reservation");
    }

    /** Same bounded namespace as the writer. Unknown paths and symlinks cannot hide obligations. */
    private static List<Path> journalFiles(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        if (Files.isSymbolicLink(root)) throw new IOException("symlink journal " + root);
        try (var walk = Files.walk(root, 2)) {
            for (Path p : walk.sorted().toList()) {
                if (p.equals(root)) continue;
                var attrs = Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                String name = p.getFileName().toString();
                if (attrs.isDirectory() && p.getParent().equals(root)
                        && (name.matches("s[0-9a-f]{2}") || name.equals("q"))) continue;
                if (!attrs.isRegularFile()) throw new IOException("unknown/symlink journal entry " + p);
                if (!(isRecord(name) || name.endsWith(".tmp") || name.endsWith(".unreadable")
                        || (p.getParent().equals(root) && name.equals("journal.lock"))
                        || p.getParent().getFileName().toString().equals("q")))
                    throw new IOException("unknown journal entry " + p);
                files.add(p);
            }
        }
        return files;
    }

    /**
     * Every identity {@link #readJournalContents} can look a record up by - its event id, its dispatch id (field or
     * file-name segment) and its file name's first segment - over every journal-* directory of the capture. The
     * bounded engine fetches committed rows for exactly these. Null, with an input problem, when the journals hold
     * more records than {@code maxRecords}: a journal is bounded by its own capacity, so this is refused, not cut.
     */
    static Set<String> journalLookupIds(Path capture, long maxRecords, Report report) {
        Set<String> ids = new HashSet<>();
        long records = 0;
        if (!Files.isDirectory(capture)) return ids;
        List<Path> dirs = new ArrayList<>();
        try (var list = Files.list(capture)) {
            for (Path p : list.sorted().toList()) {
                if (Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) && p.getFileName().toString().startsWith("journal-")) dirs.add(p);
            }
        } catch (IOException e) {
            return ids;   // readJournals reports an unreadable capture itself
        }
        for (Path dir : dirs) {
            List<Path> files;
            try {
                files = journalFiles(dir);
            } catch (IOException e) {
                continue;   // reported by readJournals
            }
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!isRecord(name)) continue;
                if (++records > maxRecords) {
                    report.inputProblems.add("the journals hold more than " + maxRecords + " records: the bounded "
                            + "reconciler refuses to hold more (raise RECONCILE_MAX_JOURNAL_RECORDS deliberately)");
                    return null;
                }
                ids.add(stripSuffix(name));
                ids.add(segmentAfterFirstDot(name));
                try {
                    JsonNode record = SoakScenario.JSON.readTree(Files.readAllBytes(file));
                    ids.add(text(record, "eventId"));
                    ids.add(text(record, "dispatchId"));
                } catch (Exception e) {
                    // unreadable: readJournals reports it; it can be looked up by name only
                }
            }
        }
        ids.remove("");
        return ids;
    }

    private static String stripSuffix(String name) {
        int dot = name.indexOf('.');
        return dot < 0 ? name : name.substring(0, dot);
    }

    /** The dispatch id is the segment after the first dot; the first segment is matched, never assumed. */
    private static String segmentAfterFirstDot(String name) {
        String base = name.replace(".dispatch.json", "").replace(".dispatch.intent", "");
        int dot = base.indexOf('.');
        return dot < 0 ? "" : base.substring(dot + 1);
    }

    private static List<String> manifestNames(Path capture, String replica) {
        Path manifest = capture.resolve("journal-" + replica + ".manifest");
        if (!Files.isRegularFile(manifest)) return null;
        List<String> names = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(manifest)) {
                if (line.contains("ABSENT")) return null;
                int space = line.lastIndexOf(' ');
                if (space < 0 || !line.startsWith("-")) continue;
                names.add(line.substring(space + 1));
            }
        } catch (IOException e) {
            return null;
        }
        return names;
    }

    // ------------------------------------------------------------------ provider receipts

    private static void readReceipts(Path capture, List<Map<String, String>> dispatches, JournalState journal,
                                     Report report, Options options) {
        readReceipts(capture, dispatches::forEach, journal, report, options);
    }

    /** {@code scanDispatches} iterates every dispatch (pending included) in order - a list in memory, a stream over
     *  bucket files when bounded. Receipts themselves are bounded by the fixture's receipt cap. */
    static void readReceipts(Path capture, Consumer<Consumer<Map<String, String>>> scanDispatches, JournalState journal,
                             Report report, Options options) {
        boolean required = options.requireReceipts();
        String level = required ? VIOLATION : NOTE;
        report.declare("provider_requests_without_dispatch_row", UNEXPLAINED);
        report.declare("receipt_dispatch_deferred", NOTE);
        report.declare("receipt_dispatch_interrupted", NOTE);
        report.declare("answered_attempt_missing_receipt", VIOLATION);
        report.declare("unknown_attempt_not_received", NOTE);
        report.declare("duplicate_dispatch_ids_at_provider", VIOLATION);
        report.declare("provider_requests_without_dispatch_header", level);
        report.declare("provider_receipts_truncated", level);
        report.declare("provider_receipts_not_captured", level);

        Path path = capture.resolve("provider-receipts.json");
        if (!Files.isRegularFile(path)) {
            report.add("provider_receipts_not_captured", level,
                    "no receipts file - NOT a count of zero receipts"
                            + (required ? "; receipts are mandatory for this profile" : "; declared profile limit"));
            return;
        }
        JsonNode root;
        try {
            root = SoakScenario.JSON.readTree(Files.readAllBytes(path));
        } catch (IOException e) {
            report.add("provider_receipts_not_captured", level, "receipts unreadable: " + e);
            return;
        }
        if (root.path("requestJournalDisabled").asBoolean(false)) {
            report.add("provider_receipts_not_captured", level,
                    "the fixture answered with its request journal disabled - NOT a count of zero receipts");
            return;
        }
        report.receiptsCaptured = true;

        List<String> received = new ArrayList<>();
        int headerless = 0;
        for (JsonNode entry : root.path("requests")) {
            String id = headerValue(entry.path("request").path("headers"), DISPATCH_HEADER);
            if (blank(id)) headerless++;
            else received.add(id);
        }
        report.populations.put("provider_receipts", (long) received.size() + headerless);

        if (headerless > 0) {
            report.add("provider_requests_without_dispatch_header", level,
                    headerless + " receipts carried no " + DISPATCH_HEADER + " and cannot be matched by identity");
        }
        int total = received.size() + headerless;
        boolean truncated = options.receiptCap() > 0 && total >= options.receiptCap();
        if (truncated) {
            report.add("provider_receipts_truncated", level,
                    "journal held " + total + " entries at its cap of " + options.receiptCap()
                            + "; earlier attempts were discarded and cannot be reconciled");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String id : received) {
            if (!seen.add(id)) report.add("duplicate_dispatch_ids_at_provider", VIOLATION, id);
        }
        Set<String> recorded = new HashSet<>();
        scanDispatches.accept(d -> {
            String id = val(d, "dispatch_id");
            if (!blank(id) && seen.contains(id)) recorded.add(id);
        });
        for (String id : seen) {
            if (recorded.contains(id)) continue;
            if (journal.pendingDispatchIds.contains(id)) report.add("receipt_dispatch_deferred", NOTE, id);
            else if (journal.intentDispatchIds.contains(id)) report.add("receipt_dispatch_interrupted", NOTE, id
                    + " (dispatch intent only; recovers as UNKNOWN)");
            else report.add("provider_requests_without_dispatch_row", UNEXPLAINED, id);
        }
        if (truncated) return;   // a truncated journal cannot say what did NOT arrive; its truncation already counts
        scanDispatches.accept(d -> {
            String outcome = val(d, "outcome");
            if (!REACHED_OR_MAY_HAVE.contains(outcome)) return;   // NOT_SENT legitimately has no receipt
            String id = val(d, "dispatch_id");
            if (seen.contains(id)) return;
            if (ANSWERED.contains(outcome)) {
                // The provider answered it, so the provider's own journal must hold it.
                report.add("answered_attempt_missing_receipt", VIOLATION, id + " outcome=" + outcome);
            } else {
                report.add("unknown_attempt_not_received", NOTE, id + " (no answer observed; may never have arrived)");
            }
        });
    }

    private static String headerValue(JsonNode headers, String name) {
        if (headers == null || headers.isMissingNode()) return "";
        var fields = headers.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if (!field.getKey().equalsIgnoreCase(name)) continue;
            JsonNode v = field.getValue();
            if (v.isArray()) return v.size() > 0 ? v.get(0).asText("") : "";
            return v.asText("");
        }
        return "";
    }

    // ------------------------------------------------------------------ rendering

    static String render(Path evidence, Report report, boolean requireReceipts) {
        StringBuilder out = new StringBuilder();
        out.append("RECONCILIATION of ").append(evidence).append('\n');
        out.append("client request -> usage_events.client_request_id -> request_id -> attempt_id"
                + " == provider_dispatches.dispatch_id == ").append(DISPATCH_HEADER).append('\n');
        out.append("VIOLATION and UNEXPLAINED both fail qualification; NOTE is explained by a documented rule.\n");
        out.append("Not asserted: ledger rows == client 2xx, one row per attempt, aggregate spend == aggregate attempt"
                + " cost. Asserted: each settled attempt's charging relationship.\n");
        out.append("provider receipts are ").append(requireReceipts ? "MANDATORY" : "not required")
                .append(" for this profile.\n");
        out.append("SCOPE ").append(report.scope).append("\n\n");

        out.append("POPULATIONS (counted apart, never summed)\n");
        for (String bucket : List.of("client_requests", "ledger_rows", "ledger_rows_pre_existing",
                "ledger_rows_seeded", "provider_attempts", "provider_attempts_pre_existing", "provider_receipts",
                "ledger_upstream_rows", "ledger_coalesced_rows", "ledger_cache_rows", "settled_pairs_matching",
                "journal_pending_settlements", "journal_pending_dispatches", "journal_intents")) {
            out.append(String.format("  %-38s %8d%n", bucket, report.population(bucket)));
        }
        out.append('\n');

        out.append("MONEY (estimates, unknowns, unidentified and deferred amounts kept apart)\n");
        for (String bucket : List.of("ledger_spend_observed", "ledger_spend_estimated", "ledger_spend_unidentified",
                "attempt_cost_observed", "attempt_cost_estimated", "attempt_cost_error_response",
                "journal_deferred_cost")) {
            out.append(String.format("  %-38s %s%n", bucket, report.money(bucket).toPlainString()));
        }
        out.append("  unresolved attempts (UNKNOWN, may have been billed): ")
                .append(report.count("attempt_usage_unresolved")).append("\n\n");

        if (!report.inputProblems.isEmpty()) {
            out.append("INPUTS MISSING OR MALFORMED - the categories below are not exhaustive:\n");
            for (String p : report.inputProblems) out.append("  - ").append(p).append('\n');
            out.append('\n');
        }
        for (String level : List.of(VIOLATION, UNEXPLAINED, NOTE)) {
            out.append(level).append("S\n");
            List<String> names = new ArrayList<>(report.categories());
            names.sort(Comparator.naturalOrder());
            for (String category : names) {
                if (!level.equals(report.severityOf(category))) continue;
                int n = report.count(category);
                out.append(String.format("  %-46s %6d%n", category, n));
                for (String key : report.keys(category).stream().limit(10).toList()) {
                    out.append("      ").append(key).append('\n');
                }
                if (n > 10) out.append("      ... ").append(n - 10).append(" more\n");
            }
            out.append('\n');
        }
        out.append(String.format("SUMMARY violations=%d unexplained=%d notes=%d receipts_captured=%s%n",
                report.total(VIOLATION), report.total(UNEXPLAINED), report.total(NOTE), report.receiptsCaptured));
        out.append("VERDICT ").append(report.verdict()).append('\n');
        return out.toString();
    }

    // ------------------------------------------------------------------ csv + scoping

    enum Placement { IN, BEFORE, UNREADABLE }

    /** Decides, per row, whether it belongs to the run. {@code column} must exist in the header. */
    interface RowScope {
        String column();
        Placement place(Map<String, String> row);
    }

    static final RowScope ALL = new RowScope() {
        public String column() { return null; }
        public Placement place(Map<String, String> row) { return Placement.IN; }
    };

    /** Lexicographic against psql's rendering: "2026-09-16 14:03:46.221189+00" >= "2026-09-16 14:03:46". */
    static RowScope timeScope(String since, String column) {
        return new RowScope() {
            public String column() { return column; }
            public Placement place(Map<String, String> row) {
                String at = val(row, column);
                if (blank(at) || at.length() < since.length()) return Placement.UNREADABLE;
                return at.compareTo(since) >= 0 ? Placement.IN : Placement.BEFORE;
            }
        };
    }

    /** Rows with id strictly above a boundary captured after seeding completed. */
    static RowScope idScope(long maxId) {
        return new RowScope() {
            public String column() { return "id"; }
            public Placement place(Map<String, String> row) {
                try {
                    return Long.parseLong(val(row, "id")) > maxId ? Placement.IN : Placement.BEFORE;
                } catch (NumberFormatException e) {
                    return Placement.UNREADABLE;
                }
            }
        };
    }

    static List<Map<String, String>> readTable(Path path, List<String> required, Report report) {
        return readTable(path, required, report, ALL, null, null);
    }

    /** Rows retained before the reader refuses to hold more. Not final: a safety net nothing can reach is a
     *  safety net nothing has tested. A six-hour mixed soak at 200 rps makes about 4.4 million client requests
     *  (warmup included) - above the earlier cap of 4,000,000, which would have refused the run's own evidence after
     *  the load ended. Memory per row is what {@link CompactRow} bounds; reconcile.sh's heap is sized to match
     *  (RECONCILE_HEAP), from the measured two-hour footprint. */
    static int MAX_RETAINED_ROWS = Integer.parseInt(SoakScenario.env("RECONCILE_MAX_ROWS", "8000000"));

    /**
     * THE ONLY COLUMNS A RETAINED ROW KEEPS: every column a check reads, the scope columns, and nothing else. A
     * usage_events row has about forty columns and the checks read about a dozen; holding all of them in a
     * LinkedHashMap per row put a ten-minute mixed smoke (144,000 requests) over half a gigabyte of heap, so a
     * two-hour soak could not have been reconciled at all. {@code ReconcilerTest} extracts every column named in a
     * {@code val(row, "...")} call from this source and fails if one is missing here, so a new check cannot read a
     * dropped column as blank.
     */
    static final Set<String> READ_COLUMNS = Set.of(
            // client outcomes
            "client_request_id", "http_status", "error_code", "id_echoed", "cohort", "cache_header", "cancelled",
            "stream_chunks", "stream_done",
            // ledger
            "event_id", "request_id", "attempt_id", "origin", "usage_provenance", "status", "error_type", "cost_usd",
            "total_tokens", "cache_hit", "id", "trace_id", "created_at",
            // provider dispatches
            "dispatch_id", "sequence_no", "outcome", "prompt_tokens", "completion_tokens", "dispatched_at",
            // reservation manifest (optional: a RELEASED row's store outcome, gate 2 of 25 September 2026)
            "apply_status");

    /** Distinct values a table may share before new ones stop being deduplicated. Statuses, provenances, outcomes,
     *  cohorts, token counts and the stub's fixed cost repeat on every row; identities (UUIDs) never do, and a
     *  bounded map keeps the identities from growing it without limit. */
    static final int INTERN_LIMIT = 200_000;

    /** One String per distinct value within a table: a two-hour mixed soak's evidence needed between 3 and 6 GB of
     *  heap with every repeated value held separately, which put a six-hour run beyond the host. */
    static String intern(Map<String, String> interned, String value) {
        if (value == null || value.length() > 64) return value;   // long values are prompts' hashes or text, unshared
        String seen = interned.get(value);
        if (seen != null) return seen;
        if (interned.size() < INTERN_LIMIT) interned.put(value, value);
        return value;
    }

    /** A retained CSV record: the kept columns' values against one index shared by every row of its table. */
    static final class CompactRow extends java.util.AbstractMap<String, String> {
        private final Map<String, Integer> index;
        private final String[] values;

        CompactRow(Map<String, Integer> index, String[] values) {
            this.index = index;
            this.values = values;
        }

        /** The table's shared column index and this row's values, for bucket serialisation (bounded engine). */
        Map<String, Integer> columnIndex() { return index; }
        String[] rawValues() { return values; }

        @Override
        public String get(Object column) {
            Integer i = index.get(column);
            return i == null ? null : values[i];
        }

        @Override
        public boolean containsKey(Object column) {
            return index.containsKey(column);
        }

        @Override
        public int size() {
            return index.size();
        }

        @Override
        public Set<Entry<String, String>> entrySet() {
            Set<Entry<String, String>> entries = new java.util.LinkedHashSet<>();
            index.forEach((column, i) -> entries.add(new java.util.AbstractMap.SimpleImmutableEntry<>(column, values[i])));
            return entries;
        }
    }

    /**
     * Streams the file and keeps only what this run is about: each record is built, placed by the scope, and
     * dropped if it precedes the run. Reading a 1.1 GB usage_events.csv whole once killed a reproduction with an
     * OutOfMemoryError at its very last step. {@code everyRow} sees every well-formed record, retained or not.
     */
    static List<Map<String, String>> readTable(Path path, List<String> required, Report report, RowScope scope,
                                               String what, Consumer<Map<String, String>> everyRow) {
        List<Map<String, String>> table = new ArrayList<>();
        long[] refused = new long[1];
        boolean read = scanTable(path, required, report, scope, what, everyRow, row -> {
            if (table.size() >= MAX_RETAINED_ROWS) {
                refused[0]++;
                return;
            }
            table.add(row);
        });
        if (!read) return List.of();
        if (refused[0] > 0) {
            report.inputProblems.add(path.getFileName() + " holds more rows than this reader will retain ("
                    + refused[0] + " beyond " + MAX_RETAINED_ROWS + "): scope the run, or raise RECONCILE_MAX_ROWS "
                    + "deliberately. The report below covers only the retained rows.");
        }
        return table;
    }

    /**
     * The streaming core of {@link #readTable}: every input check, the scope and {@code everyRow} exactly as before,
     * and each in-scope row handed to {@code sink} instead of being retained (bounded reconciliation, 2 October 2026:
     * the in-memory reader kept 29.6 million rows of a 24-hour run and exhausted a 10 GB heap). False when the file
     * could not be read at all (absent, unreadable or empty), in which case the problem is already recorded.
     */
    static boolean scanTable(Path path, List<String> required, Report report, RowScope scope, String what,
                             Consumer<Map<String, String>> everyRow, Consumer<Map<String, String>> sink) {
        if (what != null) report.declare(what + "_scope_unreadable", UNEXPLAINED);
        if (!Files.isRegularFile(path)) {
            report.inputProblems.add(path.getFileName() + " is absent (" + path + ") - not a count of zero rows");
            return false;
        }
        List<String> header = new ArrayList<>();
        Map<String, Integer> keptIndex = new LinkedHashMap<>();
        List<Integer> keptPositions = new ArrayList<>();
        Map<String, String> interned = new java.util.HashMap<>();
        long[] counters = new long[4];   // 0 records, 1 before scope, 2 unused (capacity moved to readTable), 3 malformed
        boolean[] usable = {true};
        try {
            streamCsv(path, row -> {
                counters[0]++;
                if (counters[0] == 1) {
                    header.addAll(row);
                    for (String column : required) {
                        if (!header.contains(column)) {
                            report.inputProblems.add(path.getFileName() + " has no column '" + column
                                    + "'; header=" + header);
                            usable[0] = false;
                        }
                    }
                    if (scope.column() != null && !header.contains(scope.column())) {
                        report.inputProblems.add(path.getFileName() + " cannot be scoped: no column '"
                                + scope.column() + "'");
                        usable[0] = false;
                    }
                    for (int c = 0; c < header.size(); c++) {
                        String column = header.get(c);
                        if ((READ_COLUMNS.contains(column) || required.contains(column)
                                || column.equals(scope.column())) && !keptIndex.containsKey(column)) {
                            keptIndex.put(column, keptIndex.size());
                            keptPositions.add(c);
                        }
                    }
                    return;
                }
                if (!usable[0]) return;   // a file without its columns is not read as if it had them
                if (row.size() == 1 && row.get(0).isEmpty()) return;
                if (row.size() != header.size()) {
                    if (counters[3]++ < 20) {
                        report.inputProblems.add(path.getFileName() + " record " + counters[0] + " has " + row.size()
                                + " fields, header has " + header.size());
                    }
                    return;
                }
                String[] kept = new String[keptPositions.size()];
                for (int k = 0; k < kept.length; k++) kept[k] = intern(interned, row.get(keptPositions.get(k)));
                Map<String, String> map = new CompactRow(keptIndex, kept);
                if (everyRow != null) everyRow.accept(map);

                switch (scope.place(map)) {
                    case BEFORE -> { counters[1]++; return; }
                    case UNREADABLE -> report.add(what + "_scope_unreadable", UNEXPLAINED,
                            val(map, "ledger".equals(what) ? "event_id" : "dispatch_id") + " "
                                    + scope.column() + "=" + orNone(val(map, scope.column())));
                    case IN -> { }
                }
                sink.accept(map);
            });
        } catch (IOException e) {
            report.inputProblems.add(path.getFileName() + " is unreadable: " + e);
            return false;
        }
        if (counters[0] == 0) {
            report.inputProblems.add(path.getFileName() + " is empty (not even a header)");
            return false;
        }
        if (counters[3] > 20) {
            report.inputProblems.add(path.getFileName() + ": " + counters[3] + " malformed records in total");
        }
        if (what != null) {
            report.populations.put("ledger".equals(what) ? "ledger_rows_pre_existing" : "provider_attempts_pre_existing",
                    counters[1]);
        }
        return true;
    }

    /**
     * RFC4180 over a stream, one record at a time. psql quotes any field containing a comma, a quote or a NEWLINE,
     * so records are not lines.
     */
    static void streamCsv(Path path, Consumer<List<String>> sink) throws IOException {
        char[] buf = new char[1 << 16];
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        boolean pendingQuote = false;   // a '"' inside a quoted field: an escaped quote, or the closing one
        try (java.io.Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            int n;
            while ((n = reader.read(buf)) != -1) {
                for (int i = 0; i < n; i++) {
                    char ch = buf[i];
                    if (pendingQuote) {
                        pendingQuote = false;
                        if (ch == '"') { field.append('"'); continue; }
                        quoted = false;
                    }
                    if (quoted) {
                        if (ch == '"') pendingQuote = true;
                        else field.append(ch);
                        continue;
                    }
                    if (ch == '"') {
                        quoted = true;
                    } else if (ch == ',') {
                        row.add(field.toString());
                        field.setLength(0);
                    } else if (ch == '\n') {
                        row.add(field.toString());
                        field.setLength(0);
                        sink.accept(new ArrayList<>(row));
                        row.clear();
                    } else if (ch != '\r') {
                        field.append(ch);
                    }
                }
            }
        }
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            sink.accept(new ArrayList<>(row));
        }
    }

    /** RFC4180 over a whole string. */
    static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch != '"') { field.append(ch); continue; }
                if (i + 1 < text.length() && text.charAt(i + 1) == '"') { field.append('"'); i++; }
                else quoted = false;
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',') {
                row.add(field.toString()); field.setLength(0);
            } else if (ch == '\n') {
                row.add(field.toString()); field.setLength(0); rows.add(row); row = new ArrayList<>();
            } else if (ch != '\r') {
                field.append(ch);
            }
        }
        if (field.length() > 0 || !row.isEmpty()) { row.add(field.toString()); rows.add(row); }
        return rows;
    }

    static Map<String, List<Map<String, String>>> index(List<Map<String, String>> rows, String column) {
        Map<String, List<Map<String, String>>> by = new LinkedHashMap<>();
        for (Map<String, String> r : rows) {
            String k = val(r, column);
            if (!blank(k)) by.computeIfAbsent(k, x -> new ArrayList<>()).add(r);
        }
        return by;
    }

    static Set<String> values(List<Map<String, String>> rows, String column) {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, String> r : rows) {
            String v = val(r, column);
            if (!blank(v)) out.add(v);
        }
        return out;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? "" : v.asText("");
    }

    static String val(Map<String, String> row, String column) {
        String v = row.get(column);
        return v == null ? "" : v.trim();
    }

    static boolean blank(String s) { return s == null || s.isEmpty(); }

    private static String orNone(String s) { return blank(s) ? "(none)" : s; }

    private static BigDecimal cost(String raw, String key, Report report) {
        if (blank(raw)) return null;
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException e) {
            report.add("unparseable_cost_value", VIOLATION, key + " cost_usd=" + raw);
            return null;
        }
    }

    private static boolean charged(BigDecimal cost) { return cost != null && cost.signum() > 0; }

    static long number(String raw) {
        if (blank(raw)) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
