package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * RECONCILIATION over a retained evidence directory.
 *
 * <p><b>What this answers, per logical request.</b> Which physical attempts it made; which of those the provider
 * actually received; what usage was observed, estimated or unknown; whether settlement was committed, deferred,
 * rejected or unresolved; and which ledger entry belongs to each attempt. It runs over the CSVs and journal copies
 * {@code capture_evidence} retains, NOT over a live database, because the questions only become interesting after
 * the estate is gone - which is exactly when the 16 September evidence ran out.
 *
 * <p><b>The identities are the ones the gateway already mints.</b> No new scheme:
 * {@code X-Request-ID} -> {@code usage_events.client_request_id} -> {@code usage_events.request_id} ->
 * {@code usage_events.attempt_id}, which IS {@code provider_dispatches.dispatch_id}, which IS the value the
 * {@code X-Pointsman-Dispatch-Id} header carries upstream and the provider fixture records.
 *
 * <p><b>Four separate populations.</b> Client requests, physical provider attempts, request-ledger rows and
 * journal records are counted apart and never summed. Retries and fallbacks make several attempts for one request;
 * a COALESCED delivery references a leader's attempt without settling it again; UNKNOWN means usage is UNRESOLVED,
 * not zero; NOT_SENT legitimately has no provider receipt. None of the following is asserted: that ledger rows
 * equal client 2xx, that every attempt has its own ledger row, that every non-2xx request cost nothing, or that
 * two rows naming one attempt are necessarily a duplicate settlement.
 *
 * <p><b>Settlement attempted is not settlement committed - and neither is a leftover file a double charge.</b> A
 * record still in a replica's journal is a durable write not yet delivered: deferred. A record whose row is ALSO
 * in the database is the legitimate crash window between committing and unlinking, not duplicate billing. A fact
 * absent from both is UNACCOUNTED IN THE CAPTURED EVIDENCE - not "lost money" - until dispatch, admission and
 * capture completeness say something stronger.
 */
public final class Reconciler {

    static final String VIOLATION = "VIOLATION";
    static final String UNMATCHED = "UNMATCHED";
    static final String NOTE = "NOTE";

    static final String DISPATCH_HEADER = "X-Pointsman-Dispatch-Id";

    static final Set<String> DISPATCH_OUTCOMES =
            Set.of("OBSERVED", "ESTIMATED", "ERROR_RESPONSE", "UNKNOWN", "NOT_SENT");
    /** Left the gateway, or may have. NOT_SENT is the only outcome proven not to have. */
    static final Set<String> REACHED_OR_MAY_HAVE = Set.of("OBSERVED", "ESTIMATED", "ERROR_RESPONSE", "UNKNOWN");
    static final Set<String> ORIGINS = Set.of("UPSTREAM", "COALESCED", "CACHE");
    static final Set<String> PROVENANCES = Set.of("OBSERVED", "ESTIMATED", "UNKNOWN");

    static final List<String> CLIENT_COLUMNS =
            List.of("client_request_id", "phase", "class", "replica", "http_status", "error_code", "id_echoed");
    static final List<String> LEDGER_COLUMNS =
            List.of("event_id", "request_id", "client_request_id", "attempt_id", "origin", "usage_provenance",
                    "status", "error_type", "cost_usd", "total_tokens", "cache_hit");
    static final List<String> DISPATCH_COLUMNS =
            List.of("dispatch_id", "request_id", "sequence_no", "outcome", "http_status",
                    "prompt_tokens", "completion_tokens", "cost_usd", "usage_provenance");

    private Reconciler() { }

    // ------------------------------------------------------------------ the report

    public static final class Report {
        private final Map<String, List<String>> members = new LinkedHashMap<>();
        private final Map<String, String> severity = new LinkedHashMap<>();
        private final Map<String, BigDecimal> money = new LinkedHashMap<>();
        private final Map<String, Integer> populations = new LinkedHashMap<>();
        final List<String> inputProblems = new ArrayList<>();
        boolean receiptsCaptured;

        void add(String category, String level, String key) {
            members.computeIfAbsent(category, k -> new ArrayList<>()).add(key);
            severity.put(category, level);
        }

        /** Declare a category that legitimately has no members, so "absent" never reads as "never looked". */
        void declare(String category, String level) {
            members.computeIfAbsent(category, k -> new ArrayList<>());
            severity.put(category, level);
        }

        void addMoney(String bucket, BigDecimal amount) {
            money.merge(bucket, amount == null ? BigDecimal.ZERO : amount, BigDecimal::add);
        }

        void countIn(String bucket) { populations.merge(bucket, 1, Integer::sum); }

        public int count(String category) { return members.getOrDefault(category, List.of()).size(); }
        public List<String> keys(String category) { return List.copyOf(members.getOrDefault(category, List.of())); }
        public Set<String> categories() { return members.keySet(); }
        public String severityOf(String category) { return severity.get(category); }
        public List<String> inputProblems() { return List.copyOf(inputProblems); }
        public boolean receiptsCaptured() { return receiptsCaptured; }
        public BigDecimal money(String bucket) { return money.getOrDefault(bucket, BigDecimal.ZERO); }
        public int population(String bucket) { return populations.getOrDefault(bucket, 0); }

        public int total(String level) {
            int n = 0;
            for (Map.Entry<String, String> e : severity.entrySet()) {
                if (e.getValue().equals(level)) n += count(e.getKey());
            }
            return n;
        }

        public boolean hasViolations() { return total(VIOLATION) > 0; }
    }

    // ------------------------------------------------------------------ entry points

    public static void main(String[] args) throws IOException {
        Path evidence = Path.of(args.length > 0 ? args[0] : SoakScenario.env("EVIDENCE", "out"));
        boolean requireReceipts = !SoakScenario.env("RECONCILE_REQUIRE_RECEIPTS", "1").equals("0");
        Report report = reconcile(evidence, requireReceipts);
        String text = render(evidence, report, requireReceipts)
                + "SCOPE " + (blank(SoakScenario.env("RECONCILE_SINCE", ""))
                        ? "every retained row (RECONCILE_SINCE unset: seeded history is counted too)\n"
                        : "rows at or after " + SoakScenario.env("RECONCILE_SINCE", "") + "\n");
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
        System.exit(report.hasViolations() ? 30 : 0);
    }

    public static Report reconcile(Path evidence) throws IOException {
        return reconcile(evidence, false);
    }

    public static Report reconcile(Path evidence, boolean requireReceipts) throws IOException {
        return reconcile(evidence, requireReceipts,
                number(SoakScenario.env("FIXTURE_JOURNAL_ENTRIES", "150000")),
                SoakScenario.env("RECONCILE_SINCE", ""));
    }

    public static Report reconcile(Path evidence, boolean requireReceipts, long receiptCap) throws IOException {
        return reconcile(evidence, requireReceipts, receiptCap, "");
    }

    /**
     * @param requireReceipts the fault profile MUST prove which sends the provider received, so a failed capture
     *                        or a truncated journal fails the gate instead of becoming an accepted limitation.
     *                        A profile that declares up front that it keeps no receipts passes false, and the
     *                        resulting qualification limit is stated in the report rather than hidden.
     * @param receiptCap      the fixture's bounded journal size. A receipt count at or above it is not evidence
     *                        of what arrived; it is evidence the record is incomplete.
     * @param since           run start in PSQL's rendering - "2026-09-16 14:03:46", a SPACE separator, not the
     *                        ISO "T". The comparison is lexicographic, and ' ' sorts before 'T', so an ISO
     *                        start silently discards every row from the start date: the run scopes away its own
     *                        traffic. Or "" for no
     *                        scoping. A ledger seeded with five million historical rows otherwise drowns the
     *                        run's own traffic: the totals stay arithmetically true and become useless, and the
     *                        reader is left subtracting the seed by hand, which is where mistakes about money
     *                        get made. Rows outside the window are counted as pre-existing, never silently
     *                        dropped.
     */
    public static Report reconcile(Path evidence, boolean requireReceipts, long receiptCap, String since)
            throws IOException {
        Report report = new Report();
        Path capture = evidence.resolve("capture");

        List<Map<String, String>> clients = readTable(evidence.resolve("client-outcomes.csv"), CLIENT_COLUMNS, report);
        // Scoped DURING the parse, never after it. usage_events for a five-million-row ledger is about a
        // gigabyte: reading it whole and filtering afterwards killed the first counter-pause reproduction with
        // an OutOfMemoryError, after the run had already spent fourteen minutes producing the evidence.
        List<Map<String, String>> ledger = readTable(capture.resolve("usage_events.csv"), LEDGER_COLUMNS,
                report, since, "created_at", "ledger");
        List<Map<String, String>> dispatches = readTable(capture.resolve("provider_dispatches.csv"),
                DISPATCH_COLUMNS, report, since, "dispatched_at", "attempt");

        Map<String, List<Map<String, String>>> ledgerByClientId = index(ledger, "client_request_id");
        Map<String, List<Map<String, String>>> ledgerByRequestId = index(ledger, "request_id");
        Map<String, List<Map<String, String>>> dispatchByRequestId = index(dispatches, "request_id");
        Map<String, List<Map<String, String>>> dispatchById = index(dispatches, "dispatch_id");

        // The four populations, counted apart and never summed into one another.
        populations(report, clients.size(), ledger.size(), dispatches.size());

        checkDispatchRules(dispatches, report);
        checkLedgerRules(ledger, report);
        checkSettlementUniqueness(ledger, dispatchById, report);
        joinAttemptsToLedger(dispatches, ledger, ledgerByRequestId, dispatchById, report);
        joinClientsToLedger(clients, ledger, ledgerByClientId, dispatchByRequestId, report);
        readJournals(capture, ledger, dispatches, report);
        readReceipts(capture, dispatches, report, requireReceipts, receiptCap);
        return report;
    }

    // Scoping used to live here, as a filter over an already-parsed table. It moved into readTable, because
    // filtering after the parse still materialises every seeded row first - which is precisely how a 1.1 GB
    // usage_events.csv exhausted the heap at the end of a fourteen-minute run. The comparison rule is unchanged
    // and documented there: lexicographic against psql's own rendering, unreadable dates kept and named.

    private static void populations(Report report, int clients, int ledger, int dispatches) {
        report.populations.put("client_requests", clients);
        report.populations.put("ledger_rows", ledger);
        report.populations.put("provider_attempts", dispatches);
    }

    // ------------------------------------------------------------------ per-attempt rules (V52 / V53)

    private static void checkDispatchRules(List<Map<String, String>> dispatches, Report report) {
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
            if (outcome.equals("OBSERVED")) report.addMoney("attempt_cost_observed", cost);
            else if (outcome.equals("ESTIMATED")) report.addMoney("attempt_cost_estimated", cost);
            else if (outcome.equals("ERROR_RESPONSE")) report.addMoney("attempt_cost_error_response", cost);
        }
        // Retries and fallback hops are NORMAL, not a finding. Recorded so the attempt population is legible.
        attemptsPerRequest.forEach((requestId, n) -> {
            if (n > 1) report.add("request_with_multiple_attempts", NOTE, requestId + " attempts=" + n);
        });
    }

    // ------------------------------------------------------------------ per-row rules (V48 / UsageRecorder)

    private static void checkLedgerRules(List<Map<String, String>> ledger, Report report) {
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
            // A SEEDED row is not this run's spend. The fault profile inserts millions of synthetic rows
            // DIRECTLY, and their created_at is
            //     date_trunc('month', now()) + random() * (now() - date_trunc('month', now()))
            // so a fraction of them carry timestamps inside the measured window - seeding runs for minutes
            // after the run starts, and `now()` advances with it. NO timestamp boundary can separate them:
            // the seed deliberately writes rows at every instant up to and including the present. It took
            // five wrong explanations to notice that, including one filed as a gateway accounting defect.
            // The discriminator is structural instead: a seeded row was never served, so it carries no
            // request identity AND no client status. A row with a status was served and still counts.
            if (seeded(r)) {
                report.countIn("ledger_rows_seeded");
                continue;
            }
            // Spend is the sum over UPSTREAM rows; delivery counts are the sum over all rows (V48).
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

    /**
     * Two settlements of ONE physical attempt, and two ledger rows for one client request.
     *
     * <p>Only UPSTREAM rows are grouped by attempt. A COALESCED follower carries its LEADER's attempt id by design
     * and settles nothing; counting those together would invent a duplicate for every coalesced request. Several
     * rows referencing one attempt are therefore NOT in themselves duplicate settlement.
     */
    private static void checkSettlementUniqueness(List<Map<String, String>> ledger,
                                                  Map<String, List<Map<String, String>>> dispatchById,
                                                  Report report) {
        report.declare("duplicate_settlement", VIOLATION);
        report.declare("duplicate_ledger_row_for_one_client_request", VIOLATION);
        report.declare("attempt_referenced_by_several_rows", NOTE);

        Map<String, List<String>> upstreamByAttempt = new LinkedHashMap<>();
        Map<String, List<String>> anyRowByAttempt = new LinkedHashMap<>();
        Map<String, List<String>> rowsByClientId = new LinkedHashMap<>();
        for (Map<String, String> r : ledger) {
            String attempt = val(r, "attempt_id");
            String event = val(r, "event_id");
            if (!blank(attempt)) {
                anyRowByAttempt.computeIfAbsent(attempt, k -> new ArrayList<>()).add(event);
                if (val(r, "origin").equals("UPSTREAM")) {
                    upstreamByAttempt.computeIfAbsent(attempt, k -> new ArrayList<>()).add(event);
                }
            }
            String clientId = val(r, "client_request_id");
            if (!blank(clientId)) rowsByClientId.computeIfAbsent(clientId, k -> new ArrayList<>()).add(event);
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
        rowsByClientId.forEach((clientId, events) -> {
            if (events.size() > 1) {
                report.add("duplicate_ledger_row_for_one_client_request", VIOLATION, clientId + " -> " + events);
            }
        });
    }

    // ------------------------------------------------------------------ the joins

    private static void joinAttemptsToLedger(List<Map<String, String>> dispatches,
                                             List<Map<String, String>> ledger,
                                             Map<String, List<Map<String, String>>> ledgerByRequestId,
                                             Map<String, List<Map<String, String>>> dispatchById,
                                             Report report) {
        report.declare("attempt_unaccounted_in_captured_evidence", UNMATCHED);
        report.declare("ledger_row_names_unknown_attempt", UNMATCHED);

        for (Map<String, String> d : dispatches) {
            String requestId = val(d, "request_id");
            String outcome = val(d, "outcome");
            if (!REACHED_OR_MAY_HAVE.contains(outcome)) continue;   // NOT_SENT owes the ledger nothing
            if (!ledgerByRequestId.containsKey(requestId)) {
                // The REQUEST has no row at all. Not "every attempt needs a row" - retries share one row.
                report.add("attempt_unaccounted_in_captured_evidence", UNMATCHED,
                        val(d, "dispatch_id") + " request=" + requestId + " outcome=" + outcome
                                + " cost=" + orNone(val(d, "cost_usd")));
            }
        }
        if (dispatches.isEmpty()) return;   // nothing captured: do not declare every attempt_id unknown
        for (Map<String, String> r : ledger) {
            String attempt = val(r, "attempt_id");
            if (blank(attempt)) continue;
            if (!dispatchById.containsKey(attempt)) {
                report.add("ledger_row_names_unknown_attempt", UNMATCHED, val(r, "event_id") + " attempt=" + attempt);
            }
        }
    }

    private static void joinClientsToLedger(List<Map<String, String>> clients,
                                            List<Map<String, String>> ledger,
                                            Map<String, List<Map<String, String>>> ledgerByClientId,
                                            Map<String, List<Map<String, String>>> dispatchByRequestId,
                                            Report report) {
        report.declare("client_request_with_no_ledger_row", UNMATCHED);
        report.declare("ledger_row_with_no_client_request", UNMATCHED);
        report.declare("client_id_not_echoed", UNMATCHED);
        report.declare("ledger_row_without_client_request_id", NOTE);
        report.declare("seeded_ledger_row", NOTE);
        report.declare("abandoned_client_with_charged_attempt", NOTE);

        Set<String> clientIds = new LinkedHashSet<>();
        for (Map<String, String> c : clients) clientIds.add(val(c, "client_request_id"));

        for (Map<String, String> c : clients) {
            String id = val(c, "client_request_id");
            String status = val(c, "http_status");
            if (!val(c, "id_echoed").equals("yes")) {
                // No echo means the gateway may never have seen this id - or never received the request at all.
                // A client that started sending is not evidence the gateway received it.
                report.add("client_id_not_echoed", UNMATCHED, id + " status=" + status);
            }
            List<Map<String, String>> rows = ledgerByClientId.get(id);
            if (rows == null || rows.isEmpty()) {
                report.add("client_request_with_no_ledger_row", UNMATCHED,
                        id + " status=" + status + " error=" + orNone(val(c, "error_code")));
                continue;
            }
            if (status.equals("-1")) {
                for (Map<String, String> row : rows) {
                    boolean rowCharged = charged(cost(val(row, "cost_usd"), val(row, "event_id"), report));
                    boolean attemptCharged = false;
                    for (Map<String, String> d : dispatchByRequestId.getOrDefault(val(row, "request_id"), List.of())) {
                        if (charged(cost(val(d, "cost_usd"), val(d, "dispatch_id"), report))) attemptCharged = true;
                    }
                    if (rowCharged || attemptCharged) {
                        // D-A5: the vendor began inference and bills for it. Legitimate, and recorded so it is
                        // never mistaken for an unexplained charge.
                        report.add("abandoned_client_with_charged_attempt", NOTE,
                                id + " event=" + val(row, "event_id") + " provenance=" + val(row, "usage_provenance")
                                        + " error_type=" + orNone(val(row, "error_type")));
                    }
                }
            }
        }

        if (clients.isEmpty()) return;   // no client side captured: every row would look orphaned, which is false
        for (Map<String, String> r : ledger) {
            String clientId = val(r, "client_request_id");
            if (blank(clientId)) {
                if (seeded(r)) report.add("seeded_ledger_row", NOTE, val(r, "event_id"));
                else report.add("ledger_row_without_client_request_id", NOTE, val(r, "event_id"));
            } else if (!clientIds.contains(clientId)) {
                report.add("ledger_row_with_no_client_request", UNMATCHED, val(r, "event_id") + " client=" + clientId);
            }
        }
    }

    // ------------------------------------------------------------------ journals: contents, not filenames

    private static void readJournals(Path capture, List<Map<String, String>> ledger,
                                     List<Map<String, String>> dispatches, Report report) {
        report.declare("journal_pending_record", NOTE);
        report.declare("deferred_dispatch_settlement", NOTE);
        report.declare("deferred_request_settlement", NOTE);
        report.declare("journal_record_already_committed", NOTE);
        report.declare("journal_unsettled_intent", NOTE);
        report.declare("journal_record_unmatched", UNMATCHED);
        report.declare("journal_record_unreadable", UNMATCHED);
        report.declare("journal_contents_not_captured", UNMATCHED);
        report.declare("journal_not_captured", NOTE);

        Set<String> eventIds = values(ledger, "event_id");
        Set<String> requestIds = values(ledger, "request_id");
        requestIds.addAll(values(dispatches, "request_id"));
        Set<String> dispatchIds = values(dispatches, "dispatch_id");

        for (String replica : List.of("8080", "8081")) {
            Path copied = capture.resolve("journal-" + replica);
            if (Files.isDirectory(copied)) {
                readJournalContents(copied, replica, eventIds, requestIds, dispatchIds, report);
                continue;
            }
            List<String> names = manifestNames(capture, replica);
            if (names == null) {
                report.add("journal_not_captured", NOTE,
                        "journal-" + replica + " (absent or unreadable - NOT a count of zero pending records)");
                continue;
            }
            // Names alone cannot establish usage, cost, settlement outcome or commitment. Count them, say so,
            // and classify nothing.
            for (String name : names) {
                if (isRecord(name)) report.add("journal_pending_record", NOTE, "journal-" + replica + "/" + name);
            }
            report.add("journal_contents_not_captured", UNMATCHED,
                    "journal-" + replica + " kept only a manifest; settlement state cannot be established from"
                            + " filenames alone");
        }
    }

    private static void readJournalContents(Path dir, String replica, Set<String> eventIds, Set<String> requestIds,
                                            Set<String> dispatchIds, Report report) {
        List<Path> files;
        try (var paths = Files.list(dir)) {
            files = paths.sorted().toList();
        } catch (IOException e) {
            report.add("journal_not_captured", NOTE, "journal-" + replica + " unreadable: " + e);
            return;
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            if (!isRecord(name)) continue;                       // journal.lock, *.tmp
            String where = "journal-" + replica + "/" + name;
            report.add("journal_pending_record", NOTE, where);

            JsonNode record;
            try {
                record = SoakScenario.JSON.readTree(Files.readAllBytes(file));
            } catch (Exception e) {
                report.add("journal_record_unreadable", UNMATCHED, where + ": " + e.getClass().getSimpleName());
                continue;
            }
            boolean dispatchRecord = name.endsWith(".dispatch.json") || name.endsWith(".dispatch.intent");
            boolean intent = name.endsWith(".intent");

            if (dispatchRecord) {
                String dispatchId = text(record, "dispatchId");
                if (blank(dispatchId)) dispatchId = segmentAfterFirstDot(name);
                if (intent) {
                    // Written and fsynced BEFORE the send, as UNKNOWN: a crash here recovers as a send that may
                    // have been billed, never as a free one.
                    report.add("journal_unsettled_intent", NOTE, where + " dispatch=" + dispatchId
                            + " (unresolved; recovers as UNKNOWN)");
                } else if (dispatchIds.contains(dispatchId)) {
                    // Committed AND still on disk: the crash window between the database write and the unlink.
                    report.add("journal_record_already_committed", NOTE, where + " dispatch=" + dispatchId
                            + " (committed and awaiting unlink - NOT duplicate billing)");
                } else {
                    report.add("deferred_dispatch_settlement", NOTE, where + " dispatch=" + dispatchId
                            + " cost=" + orNone(text(record, "costUsd")));
                    report.addMoney("journal_deferred_cost", cost(text(record, "costUsd"), where, report));
                }
                continue;
            }

            // REQUEST-IDENTITY ALIASING, and why matching on eventId is still correct here.
            // UsageEvent.journalIdentity(UUID) assigns eventId, and append()/beginRequest() call it with the
            // REQUEST id - so for any row carrying a request identity, event_id == request_id, in this file and
            // in the usage_events column alike, because it is one field on one object. That is why a journaled
            // record's name can be a request id while write() bases the name on getEventId(). The aliasing is
            // symmetric, so comparing against usage_events.event_id still separates committed from deferred;
            // "correcting" this to requestId would report every committed record as a deferred settlement.
            String eventId = text(record, "eventId");
            String requestId = text(record, "requestId");
            if (intent) {
                report.add("journal_unsettled_intent", NOTE, where
                        + " (request intent; recovers as one 503 accounting_interrupted row)");
            } else if (!blank(eventId) && eventIds.contains(eventId)) {
                report.add("journal_record_already_committed", NOTE, where + " event=" + eventId
                        + " (committed and awaiting unlink - NOT duplicate billing)");
            } else if (!blank(eventId) || !blank(requestId)) {
                report.add("deferred_request_settlement", NOTE, where + " event=" + orNone(eventId)
                        + " cost=" + orNone(text(record, "costUsd")));
                report.addMoney("journal_deferred_cost", cost(text(record, "costUsd"), where, report));
            } else if (!requestIds.contains(stripSuffix(name)) && !dispatchIds.contains(stripSuffix(name))) {
                report.add("journal_record_unmatched", UNMATCHED,
                        where + " (carries no identity matching the retained evidence)");
            }
        }
    }

    private static boolean isRecord(String name) { return name.endsWith(".json") || name.endsWith(".intent"); }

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

    private static void readReceipts(Path capture, List<Map<String, String>> dispatches, Report report,
                                     boolean required, long cap) {
        String level = required ? VIOLATION : NOTE;
        report.declare("provider_requests_without_dispatch_row", UNMATCHED);
        report.declare("dispatch_rows_never_received_by_provider", UNMATCHED);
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
        report.populations.put("provider_receipts", received.size() + headerless);

        if (headerless > 0) {
            report.add("provider_requests_without_dispatch_header", level,
                    headerless + " receipts carried no " + DISPATCH_HEADER + " and cannot be matched by identity");
        }
        // A bounded journal silently discards the OLDEST entries, so a receipt count at or above the cap is not
        // evidence of what arrived - it is evidence the record is incomplete.
        int total = received.size() + headerless;
        if (cap > 0 && total >= cap) {
            report.add("provider_receipts_truncated", level,
                    "journal held " + total + " entries at its cap of " + cap
                            + "; earlier attempts were discarded and cannot be reconciled");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String id : received) {
            if (!seen.add(id)) report.add("duplicate_dispatch_ids_at_provider", VIOLATION, id);
        }
        Set<String> recorded = values(dispatches, "dispatch_id");
        for (String id : seen) {
            if (!recorded.contains(id)) report.add("provider_requests_without_dispatch_row", UNMATCHED, id);
        }
        for (Map<String, String> d : dispatches) {
            // NOT_SENT legitimately has no receipt: it is proven never to have left.
            if (!REACHED_OR_MAY_HAVE.contains(val(d, "outcome"))) continue;
            String id = val(d, "dispatch_id");
            if (!seen.contains(id)) {
                report.add("dispatch_rows_never_received_by_provider", UNMATCHED, id + " outcome=" + val(d, "outcome"));
            }
        }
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
        out.append("ledger rows are NOT asserted to equal client 2xx, nor one row per attempt; the documented"
                + " per-attempt lifecycle and charging rules are.\n");
        out.append("provider receipts are ").append(requireReceipts ? "MANDATORY" : "not required")
                .append(" for this profile.\n\n");

        out.append("POPULATIONS (counted apart, never summed)\n");
        for (String bucket : List.of("client_requests", "ledger_rows", "ledger_rows_pre_existing",
                "ledger_rows_seeded", "provider_attempts", "provider_attempts_pre_existing", "provider_receipts",
                "ledger_upstream_rows", "ledger_coalesced_rows", "ledger_cache_rows")) {
            out.append(String.format("  %-38s %8d%n", bucket, report.population(bucket)));
        }
        out.append('\n');

        out.append("MONEY (estimates, unknowns and deferred amounts kept separate from observed spend)\n");
        for (String bucket : List.of("ledger_spend_observed", "ledger_spend_estimated", "attempt_cost_observed",
                "attempt_cost_estimated", "attempt_cost_error_response", "journal_deferred_cost")) {
            out.append(String.format("  %-38s %s%n", bucket, report.money(bucket).toPlainString()));
        }
        out.append("  unresolved attempts (UNKNOWN, may have been billed): ")
                .append(report.count("attempt_usage_unresolved")).append('\n');
        out.append("  NOTE: UNKNOWN attempts carry no usage by constraint; that is unresolved, not zero cost.\n\n");

        if (!report.inputProblems.isEmpty()) {
            out.append("INPUTS MISSING OR MALFORMED - the categories below are not exhaustive:\n");
            for (String p : report.inputProblems) out.append("  - ").append(p).append('\n');
            out.append('\n');
        }
        for (String level : List.of(VIOLATION, UNMATCHED, NOTE)) {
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
        out.append(String.format("SUMMARY violations=%d unmatched=%d notes=%d receipts_captured=%s%n",
                report.total(VIOLATION), report.total(UNMATCHED), report.total(NOTE), report.receiptsCaptured));
        out.append("VERDICT ").append(!report.inputProblems.isEmpty() ? "INCOMPLETE"
                : report.hasViolations() ? "RULES BROKEN" : "NO RULE VIOLATIONS").append('\n');
        return out.toString();
    }

    // ------------------------------------------------------------------ csv + helpers

    static List<Map<String, String>> readTable(Path path, List<String> required, Report report) {
        return readTable(path, required, report, "", null, null);
    }

    /** Rows retained before the reader refuses to hold more. Scoped runs stay far below it; an unscoped run over
     *  a seeded ledger hits it, and is told to scope itself rather than dying. Not final: a safety net nothing
     *  can reach is a safety net nothing has tested. */
    static int MAX_RETAINED_ROWS = Integer.parseInt(SoakScenario.env("RECONCILE_MAX_ROWS", "1000000"));

    /**
     * Streams the file and keeps only what this run is about.
     *
     * <p>The previous version read the whole file into a String and parsed that into a second full copy. At
     * twenty thousand rows it was fine. At five million - a 1.1 GB usage_events.csv - it died with an
     * OutOfMemoryError AFTER a fourteen-minute run had produced the evidence, which is the worst possible moment
     * to discover a memory bug. Scoping could not save it either: the filter ran after the parse, so every
     * seeded row was materialised before being discarded.
     *
     * <p>Now the record is built, tested against the window, and dropped if it is not ours. Only the run's own
     * rows are ever held.
     */
    static List<Map<String, String>> readTable(Path path, List<String> required, Report report,
                                               String since, String timeColumn, String what) {
        if (what != null) report.declare(what + "_timestamp_unreadable", UNMATCHED);
        if (!Files.isRegularFile(path)) {
            report.inputProblems.add(path.getFileName() + " is absent (" + path + ") - not a count of zero rows");
            return List.of();
        }
        List<Map<String, String>> table = new ArrayList<>();
        List<String> header = new ArrayList<>();
        long[] counters = new long[3];   // 0 = records seen, 1 = pre-existing, 2 = refused for capacity
        try {
            streamCsv(path, row -> {
                counters[0]++;
                if (counters[0] == 1) {
                    header.addAll(row);
                    for (String column : required) {
                        if (!header.contains(column)) {
                            report.inputProblems.add(path.getFileName() + " has no column '" + column
                                    + "'; header=" + header);
                        }
                    }
                    return;
                }
                if (row.size() == 1 && row.get(0).isEmpty()) return;
                if (row.size() != header.size()) {
                    // A short or long record means the file is not what it claims; pairing it by name would
                    // quietly attach values to the wrong columns.
                    report.inputProblems.add(path.getFileName() + " record " + counters[0] + " has " + row.size()
                            + " fields, header has " + header.size());
                    return;
                }
                Map<String, String> map = new LinkedHashMap<>();
                for (int c = 0; c < header.size(); c++) map.put(header.get(c), row.get(c));

                if (!blank(since) && timeColumn != null) {
                    String at = val(map, timeColumn);
                    if (blank(at) || at.length() < since.length()) {
                        // Kept, not dropped: an unreadable date is an evidence problem, and discarding it would
                        // quietly shrink the population the whole report is about.
                        report.add(what + "_timestamp_unreadable", UNMATCHED,
                                val(map, "ledger".equals(what) ? "event_id" : "dispatch_id")
                                        + " " + timeColumn + "=" + orNone(at));
                    } else if (at.compareTo(since) < 0) {
                        counters[1]++;
                        return;
                    }
                }
                if (table.size() >= MAX_RETAINED_ROWS) {
                    counters[2]++;
                    return;
                }
                table.add(map);
            });
        } catch (IOException e) {
            report.inputProblems.add(path.getFileName() + " is unreadable: " + e);
            return List.of();
        }
        if (counters[0] == 0) {
            report.inputProblems.add(path.getFileName() + " is empty (not even a header)");
            return List.of();
        }
        if (what != null) {
            report.populations.put("ledger".equals(what) ? "ledger_rows_pre_existing" : "provider_attempts_pre_existing",
                    (int) Math.min(Integer.MAX_VALUE, counters[1]));
        }
        if (counters[2] > 0) {
            report.inputProblems.add(path.getFileName() + " holds more rows than this reader will retain ("
                    + counters[2] + " beyond " + MAX_RETAINED_ROWS + "): scope the run with RECONCILE_SINCE, or "
                    + "raise RECONCILE_MAX_ROWS deliberately. The report below covers only the retained rows.");
        }
        return table;
    }

    /**
     * RFC4180 over a stream, emitting one record at a time so nothing larger than a single record is ever held.
     * psql quotes any field containing a comma, a quote or a NEWLINE, so records are not lines and a readLine
     * loop would split them in the wrong places.
     */
    static void streamCsv(Path path, java.util.function.Consumer<List<String>> sink) throws IOException {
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
                        // fall through: this character still needs its normal handling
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

    /** RFC4180: psql quotes any field holding a comma, a quote or a newline - an error_class routinely does. */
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

    private static Map<String, List<Map<String, String>>> index(List<Map<String, String>> rows, String column) {
        Map<String, List<Map<String, String>>> by = new LinkedHashMap<>();
        for (Map<String, String> r : rows) {
            String k = val(r, column);
            if (!blank(k)) by.computeIfAbsent(k, x -> new ArrayList<>()).add(r);
        }
        return by;
    }

    private static Set<String> values(List<Map<String, String>> rows, String column) {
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

    /**
     * A row the harness INSERTED rather than the gateway served: no request identity and no client status.
     * Deliberately conservative - a row carrying a status was served by something and is never written off as
     * seed, so this category cannot swallow a real unidentified delivery.
     */
    private static boolean seeded(Map<String, String> row) {
        return blank(val(row, "request_id")) && blank(val(row, "status")) && blank(val(row, "attempt_id"));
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

    private static long number(String raw) {
        if (blank(raw)) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
