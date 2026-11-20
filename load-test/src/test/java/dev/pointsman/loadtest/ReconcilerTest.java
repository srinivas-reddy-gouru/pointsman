package dev.pointsman.loadtest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * NEGATIVE FIXTURES FOR THE RECONCILIATION, asserted on the VERDICT.
 *
 * <p>Review of 16 September found the first version counted a served request with no settlement anywhere, and a
 * ledger charge that disagreed with its attempt, and then passed both: its tests asserted that a category had a
 * member, never that the run failed. The driver acts on the verdict, so every negative fixture here asserts
 * {@code qualifies()} or {@code verdict()} - a category that is counted and then waved through is not a gate.
 *
 * <p>The positive fixtures matter as much: a coalesced delivery, a retry, a shed request, a deferred settlement and
 * a leftover journal file beside its committed row must all still qualify, or the gate fails runs for evidence
 * that is correct.
 */
class ReconcilerTest {

    static final String CLIENT_HEADER = FaultScenario.CLIENT_OUTCOME_HEADER;
    static final String LEDGER_HEADER = "event_id,request_id,client_request_id,attempt_id,origin,"
            + "usage_provenance,status,error_type,cost_usd,total_tokens,cache_hit";
    static final String DISPATCH_HEADER = "dispatch_id,request_id,sequence_no,outcome,http_status,"
            + "prompt_tokens,completion_tokens,cost_usd,usage_provenance";

    static final String CLIENT_OK = "ltc-cap-A-1,FAULT,CAPPED,A,1700000000000,42,200,(none),yes";
    static final String LEDGER_OK = "E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false";
    static final String DISPATCH_OK = "D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED";

    @Test void epochSettlementIsReconciled(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Path slot = Files.createDirectory(journal(dir, "8080").resolve("s00"));
        Files.writeString(slot.resolve("R1.D7.dispatch.json"),
                "{\"dispatchId\":\"D7\",\"requestId\":\"R1\",\"outcome\":\"OBSERVED\",\"costUsd\":\"0.000300\"}");
        var report = Reconciler.reconcile(dir);
        assertThat(report.count("deferred_dispatch_settlement")).isEqualTo(1);
        assertThat(report.qualifies()).isTrue();
    }

    @Test void unknownJournalDirectoryRefusesQualification(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.createDirectory(journal(dir, "8080").resolve("forgotten"));
        assertThat(Reconciler.reconcile(dir).qualifies()).isFalse();
    }

    @Test void quarantineDoesNotMasqueradeAsDrained(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Path q = Files.createDirectory(journal(dir, "8080").resolve("q"));
        Files.writeString(q.resolve("damaged.unreadable"), "broken");
        var report = Reconciler.reconcile(dir);
        assertThat(report.count("journal_record_unreadable")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    // ---------------------------------------------------------------- green baseline

    @Test
    @DisplayName("consistent evidence reconciles and qualifies")
    void aCleanRunReconciles(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.inputProblems()).isEmpty();
        assertThat(report.qualifies()).isTrue();
        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.population("client_requests")).isEqualTo(1);
        assertThat(report.population("settled_pairs_matching")).isEqualTo(1);
        assertThat(report.money("ledger_spend_observed")).isEqualByComparingTo(new BigDecimal("0.000100"));
    }

    @Test
    @DisplayName("the SOAK's client outcomes, written in its own header, reconcile rather than read as incomplete")
    void soakClientOutcomesAreReadable(@TempDir Path dir) throws IOException {
        // The reconciler required a `class` column that only the fault harness writes. The soak's OutcomeLog writes
        // `cohort`, so every soak reconciliation would have stopped at INCOMPLETE before checking a single charge.
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        write(dir.resolve("client-outcomes.csv"), SoakScenario.OutcomeLog.HEADER_V1,
                List.of("lts-r1-new-A-1,new,MEASURED,A,1700000000000,300,200,(none),yes,MISS,0,no,no,60,1700000000000,0,0"));
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER,
                List.of("E1,R1,lts-r1-new-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false"));
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER, List.of(DISPATCH_OK));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.inputProblems()).isEmpty();
        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.population("settled_pairs_matching")).isEqualTo(1);

        // Retained pre-observation captures still use this exact fourteen-column schema.
        // Keep it literal: deriving it from the current header would hide schema drift.
        String legacyHeader = "client_request_id,cohort,phase,replica,started_at_ms,latency_ms,"
                + "http_status,error_code,id_echoed,cache_header,stream_chunks,stream_done,cancelled,prompt_chars";
        String legacyRow = "lts-r1-new-A-1,new,MEASURED,A,1700000000000,300,200,(none),yes,MISS,0,no,no,60";
        write(dir.resolve("client-outcomes.csv"), legacyHeader, List.of(legacyRow));
        Reconciler.Report legacy = Reconciler.reconcile(dir);
        assertThat(legacy.inputProblems()).isEmpty();
        assertThat(legacy.verdict()).isEqualTo("RECONCILED");
        assertThat(legacy.population("settled_pairs_matching")).isEqualTo(1);

        // Neither backward compatibility nor fixture repair permits padding a short row.
        write(dir.resolve("client-outcomes.csv"), SoakScenario.OutcomeLog.HEADER_V1, List.of(legacyRow));
        Reconciler.Report mismatched = Reconciler.reconcile(dir);
        assertThat(mismatched.inputProblems()).anyMatch(p -> p.contains("14 fields, header has 17"));
        assertThat(mismatched.verdict()).isEqualTo("INCOMPLETE");
        assertThat(mismatched.qualifies()).isFalse();
    }

    @Test
    @DisplayName("every column a check reads is retained by the compact row reader")
    void everyColumnACheckReadsIsRetained() throws IOException {
        // Rows keep only READ_COLUMNS, to fit a two-hour soak in memory. A check that reads a dropped column would
        // see "" and silently misjudge - so the column names are taken from the shipped source, not a copied list.
        String source = Files.readString(Path.of("src/main/java/dev/pointsman/loadtest/Reconciler.java"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("val\\(\\w+, \"([a-z_]+)\"\\)").matcher(source);
        java.util.Set<String> read = new java.util.TreeSet<>();
        while (m.find()) read.add(m.group(1));
        assertThat(read).as("the extraction found the checks' columns").contains("cost_usd", "cohort", "dispatch_id");
        assertThat(Reconciler.READ_COLUMNS).containsAll(read);
    }

    @Test
    @DisplayName("a retained row answers for its kept columns and nothing else, and reconciles as before")
    void compactRowsKeepWhatTheChecksRead(@TempDir Path dir) throws IOException {
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        write(dir.resolve("client-outcomes.csv"), CLIENT_HEADER, List.of(CLIENT_OK));
        // The real ledger carries many columns no check reads; they must not change the verdict.
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER + ",org_id,model,prompt_tokens,latency_ms,trace_id",
                List.of(LEDGER_OK + ",O1,gpt-load,100,42,T1"));
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER + ",provider,model", List.of(DISPATCH_OK + ",openai,gpt-load"));

        List<java.util.Map<String, String>> rows = Reconciler.readTable(capture.resolve("usage_events.csv"),
                List.of("event_id"), new Reconciler.Report());
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("cost_usd")).isEqualTo("0.000100");
        assertThat(rows.get(0).get("trace_id")).isEqualTo("T1");
        assertThat(rows.get(0).containsKey("model")).as("unread columns are not held").isFalse();
        assertThat(Reconciler.reconcile(dir).verdict()).isEqualTo("RECONCILED");
    }

    // ---------------------------------------------------------------- mixed-workload cohorts

    /** The mixed fixtures below are capture-v1 rows (17 fields); capture v2 is checked against them separately. */
    static final String SOAK_HEADER = SoakScenario.OutcomeLog.HEADER_V1;
    static final String CALL = "0.000035";

    /** One of each cohort, each settled the way the gateway documents it. */
    private static void mixedEvidence(Path dir, List<String> extraClients, List<String> extraLedger,
                                      List<String> ledgerOverrides) throws IOException {
        mixedEvidence(dir, extraClients, extraLedger, ledgerOverrides, List.of());
    }

    private static void mixedEvidence(Path dir, List<String> extraClients, List<String> extraLedger,
                                      List<String> ledgerOverrides, List<String> dispatchOverrides) throws IOException {
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        List<String> clients = new java.util.ArrayList<>(List.of(
                "lts-m-syn-A-1,syn,MEASURED,A,1,300,200,(none),yes,MISS,0,no,no,60,1,0,0",
                "lts-m-hit-B-2,hit,MEASURED,B,2,5,200,(none),yes,HIT-L1,0,no,no,60,2,0,0",
                "lts-m-sse-A-3,sse,MEASURED,A,3,320,200,(none),yes,(absent),6,yes,no,60,3,0,0",
                "lts-m-ssl-B-4,ssl,MEASURED,B,4,900,200,(none),yes,(absent),6,yes,no,60,4,0,0",
                "lts-m-ssc-A-5,ssc,MEASURED,A,5,90,200,(none),yes,(absent),2,no,yes,60,5,0,0",
                "lts-m-syc-B-6,syc,MEASURED,B,6,100,-1,client_abort,no,(absent),0,no,yes,60,6,0,0",
                "lts-m-big-A-7,big,MEASURED,A,7,310,200,(none),yes,MISS,0,no,no,8400,7,0,0"));
        clients.addAll(extraClients);
        java.util.Map<String, String> ledger = new java.util.LinkedHashMap<>();
        ledger.put("E1", "E1,R1,lts-m-syn-A-1,D1,UPSTREAM,OBSERVED,200,," + CALL + ",75,false");
        ledger.put("E2", "E2,R2,lts-m-hit-B-2,,CACHE,OBSERVED,200,,0.000000,75,true");
        ledger.put("E3", "E3,R3,lts-m-sse-A-3,D3,UPSTREAM,OBSERVED,200,," + CALL + ",75,false");
        ledger.put("E4", "E4,R4,lts-m-ssl-B-4,D4,UPSTREAM,OBSERVED,200,," + CALL + ",75,false");
        ledger.put("E5", "E5,R5,lts-m-ssc-A-5,D5,UPSTREAM,ESTIMATED,200,,0.000004,17,false");
        ledger.put("E6", "E6,R6,lts-m-syc-B-6,D6,UPSTREAM,OBSERVED,200,," + CALL + ",75,false");
        ledger.put("E7", "E7,R7,lts-m-big-A-7,D7,UPSTREAM,OBSERVED,200,," + CALL + ",75,false");
        for (String o : ledgerOverrides) ledger.put(o.substring(0, o.indexOf(',')), o);
        List<String> rows = new java.util.ArrayList<>(ledger.values());
        rows.addAll(extraLedger);
        write(dir.resolve("client-outcomes.csv"), SOAK_HEADER, clients);
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER, rows);
        java.util.Map<String, String> dispatches = new java.util.LinkedHashMap<>();
        for (String d : List.of("D1,R1,1,OBSERVED,200,25,50," + CALL + ",OBSERVED",
                "D3,R3,1,OBSERVED,200,25,50," + CALL + ",OBSERVED",
                "D4,R4,1,OBSERVED,200,25,50," + CALL + ",OBSERVED",
                "D5,R5,1,ESTIMATED,200,15,2,0.000004,ESTIMATED",
                "D6,R6,1,OBSERVED,200,25,50," + CALL + ",OBSERVED",
                "D7,R7,1,OBSERVED,200,25,50," + CALL + ",OBSERVED")) {
            dispatches.put(d.substring(0, d.indexOf(',')), d);
        }
        for (String o : dispatchOverrides) dispatches.put(o.substring(0, o.indexOf(',')), o);
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER, List.copyOf(dispatches.values()));
    }

    private static Reconciler.Report reconcileMixed(Path dir) throws IOException {
        return Reconciler.reconcile(dir, new Reconciler.Options(false, 0, "", false,
                Reconciler.Options.DEFAULT_PRE_ADMISSION, new BigDecimal(CALL)));
    }

    @Test
    @DisplayName("capture v2: the trailing gateway_request_id column moves nothing - the same run reconciles identically")
    void captureV2ReconcilesExactlyAsTheSameV1Capture(@TempDir Path v1, @TempDir Path v2) throws IOException {
        mixedEvidence(v1, List.of(), List.of(), List.of());
        mixedEvidence(v2, List.of(), List.of(), List.of());
        List<String> rows = Files.readAllLines(v1.resolve("client-outcomes.csv"));
        List<String> widened = new java.util.ArrayList<>();
        widened.add(SoakScenario.OutcomeLog.HEADER);
        for (int i = 1; i < rows.size(); i++) {
            // an aborted attempt had no response headers: its gateway id is empty, never synthesised
            widened.add(rows.get(i) + "," + (rows.get(i).contains(",-1,client_abort,") ? "" : java.util.UUID.nameUUIDFromBytes(rows.get(i).getBytes())));
        }
        Files.write(v2.resolve("client-outcomes.csv"), widened);
        Reconciler.Report a = reconcileMixed(v1), b = reconcileMixed(v2);
        assertThat(b.inputProblems()).isEmpty();
        assertThat(b.verdict()).isEqualTo(a.verdict());
        assertThat(Reconciler.render(v2, b, false).replace(v2.toString(), "<evidence>"))
                .isEqualTo(Reconciler.render(v1, a, false).replace(v1.toString(), "<evidence>"));
    }

    @Test
    @DisplayName("MIXED: every cohort settled as documented reconciles, with the cancellations visible as notes")
    void aMixedRunSettledAsDocumentedReconciles(@TempDir Path dir) throws IOException {
        mixedEvidence(dir, List.of(), List.of(), List.of());
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.inputProblems()).isEmpty();
        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.count("stream_cancel_settled_estimated")).isEqualTo(1);
        assertThat(report.count("sync_cancel_settled_observed")).isEqualTo(1);
        assertThat(report.population("cohort_ssc_requests")).isEqualTo(1);
        assertThat(report.population("cohort_big_requests")).isEqualTo(1);
    }

    @Test
    @DisplayName("MIXED: a response the client saw as a cache hit, charged as an upstream call, FAILS")
    void aChargedCacheHitFails(@TempDir Path dir) throws IOException {
        mixedEvidence(dir, List.of(), List.of(),
                List.of("E2,R2,lts-m-hit-B-2,D1,UPSTREAM,OBSERVED,200,," + CALL + ",75,false"));
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("cache_hit_not_settled_as_free_cache_row")).isEqualTo(1);
    }

    @Test
    @DisplayName("MIXED: a stream read to [DONE] whose usage chunk was ignored (ESTIMATED) FAILS")
    void aCompletedStreamSettledAsAnEstimateFails(@TempDir Path dir) throws IOException {
        mixedEvidence(dir, List.of(), List.of(),
                List.of("E3,R3,lts-m-sse-A-3,,UPSTREAM,ESTIMATED,200,,0.000004,17,false"));
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("completed_call_not_observed")).isEqualTo(1);
    }

    @Test
    @DisplayName("MIXED: an aborted sync call charged twice - the settled row plus a failure row - FAILS")
    void anAbortedSyncCallWithASecondFailureRowFails(@TempDir Path dir) throws IOException {
        mixedEvidence(dir, List.of(),
                List.of("E6b,R6,lts-m-syc-B-6,,UPSTREAM,UNKNOWN,502,provider_error,0.000000,0,false"), List.of());
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("duplicate_ledger_row_for_one_client_request")).isEqualTo(1);
    }

    @Test
    @DisplayName("MIXED: an aborted sync call the gateway REFUSED, uncharged, is a documented outcome and reconciles")
    void anAbortedSyncCallThatWasRefusedUnchargedReconciles(@TempDir Path dir) throws IOException {
        // Mixed smoke 2: five sync calls aborted at 100 ms had been refused 503 budget_recovering while the counter
        // recovered at startup. The client left before reading the refusal; the gateway still wrote its one refusal
        // row, charged nothing. The first version of the cohort rule called that unexplained.
        mixedEvidence(dir, List.of(), List.of(),
                List.of("E6,R6,lts-m-syc-B-6,,UPSTREAM,UNKNOWN,503,budget_recovering,0.000000,0,false"));
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.count("sync_cancel_refused_uncharged")).isEqualTo(1);
        assertThat(report.count("sync_cancel_unexpected_settlement")).isZero();
    }

    @Test
    @DisplayName("MIXED: an aborted sync call settled as an ESTIMATE is UNEXPLAINED, not waved through")
    void anAbortedSyncCallSettledAsAnEstimateIsUnexplained(@TempDir Path dir) throws IOException {
        // A non-streaming call that keeps running settles on the provider's usage; an estimate there fits no rule.
        mixedEvidence(dir, List.of(), List.of(),
                List.of("E6,R6,lts-m-syc-B-6,D6,UPSTREAM,ESTIMATED,200,,0.000004,17,false"),
                List.of("D6,R6,1,ESTIMATED,200,15,2,0.000004,ESTIMATED"));
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("sync_cancel_unexpected_settlement")).isEqualTo(1);
    }

    @Test
    @DisplayName("MIXED: a sync call aborted before the gateway did any work, with journals captured, is documented")
    void aSyncAbortThatLeftNoGatewayRecordIsDocumentedWhenJournalsWereRead(@TempDir Path dir) throws IOException {
        // Two-hour mixed soak: one call aborted at 100 ms, three seconds into warmup, has no row - and the gateway logs
        // hold no line for its id at all: it never reached the controller. With both journals read, an admitted request
        // leaves a row or a pending record, so neither means nothing was admitted.
        mixedEvidence(dir, List.of("lts-m-syc-A-8,syc,WARMUP,A,8,100,-1,client_abort,no,(absent),0,no,yes,60,-1,-1,-1"),
                List.of(), List.of());
        Files.createDirectories(dir.resolve("capture").resolve("journal-8080"));
        Files.createDirectories(dir.resolve("capture").resolve("journal-8081"));
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.count("sync_cancel_aborted_before_gateway_work")).isEqualTo(1);
    }

    @Test
    void declaredSingleReplicaCanExplainAnEarlyAbort(@TempDir Path dir) throws IOException {
        singleReplicaAbort(dir);
        Reconciler.Report report = reconcileMixed(dir);
        assertThat(report.qualifies()).isTrue();
        assertThat(report.count("journal_not_captured")).isZero();
        assertThat(report.count("sync_cancel_aborted_before_gateway_work")).isEqualTo(1);
    }

    @Test
    void missingDeclaredReplicaFailsEvenWithNoClientGap(@TempDir Path dir) throws IOException {
        mixedEvidence(dir, List.of(), List.of(), List.of());
        Files.writeString(dir.resolve("capture/journal-replicas.txt"), "8080\n");
        assertThat(reconcileMixed(dir).qualifies()).isFalse();
    }

    @Test
    void secondDeclaredJournalCannotBeOmitted(@TempDir Path dir) throws IOException {
        singleReplicaAbort(dir);
        Files.writeString(dir.resolve("capture/journal-replicas.txt"), "8080\n8081\n");
        assertThat(reconcileMixed(dir).qualifies()).isFalse();
    }

    @Test
    void invalidDeclarationsNeverTurnZeroJournalsIntoCompleteEvidence(@TempDir Path dir) throws IOException {
        singleReplicaAbort(dir);
        for (String invalid : List.of("", "8080\n8080\n", "../8080\n", "0\n", "65536\n", "8080\n\n")) {
            Files.writeString(dir.resolve("capture/journal-replicas.txt"), invalid);
            assertThat(reconcileMixed(dir).qualifies()).as(invalid).isFalse();
        }
    }

    @Test
    void declarationCannotHideAnotherRetainedReplica(@TempDir Path dir) throws IOException {
        singleReplicaAbort(dir);
        Files.createDirectories(dir.resolve("capture/journal-8081"));
        assertThat(reconcileMixed(dir).qualifies()).isFalse();
    }

    @Test
    void requiredDeclarationCannotDisappearFromCapture(@TempDir Path dir) throws IOException {
        singleReplicaAbort(dir);
        Files.writeString(dir.resolve("capture/manifest.txt"), "required journal replicas: 8080\n");
        Files.delete(dir.resolve("capture/journal-replicas.txt"));
        assertThat(reconcileMixed(dir).qualifies()).isFalse();
    }

    private static void singleReplicaAbort(Path dir) throws IOException {
        mixedEvidence(dir, List.of("lts-m-syc-A-8,syc,WARMUP,A,8,100,-1,client_abort,no,(absent),0,no,yes,60,-1,-1,-1"),
                List.of(), List.of());
        Files.createDirectories(dir.resolve("capture/journal-8080"));
        Files.writeString(dir.resolve("capture/journal-replicas.txt"), "8080\n");
    }

    @Test
    @DisplayName("MIXED: the same abort WITHOUT journal contents cannot be told from a lost settlement, so stays UNEXPLAINED")
    void aSyncAbortWithoutJournalEvidenceStaysUnexplained(@TempDir Path dir) throws IOException {
        mixedEvidence(dir, List.of("lts-m-syc-A-8,syc,WARMUP,A,8,100,-1,client_abort,no,(absent),0,no,yes,60,-1,-1,-1"),
                List.of(), List.of());
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("client_request_without_settlement")).isEqualTo(1);
        assertThat(report.count("sync_cancel_aborted_before_gateway_work")).isZero();
    }

    @Test
    @DisplayName("MIXED: a completed call charged other than the stub's fixed price FAILS when the price is known")
    void anUnexpectedCallCostFails(@TempDir Path dir) throws IOException {
        // Ledger and attempt agree with each other, so only the cohort's price expectation can catch it.
        mixedEvidence(dir, List.of(), List.of(),
                List.of("E7,R7,lts-m-big-A-7,D7,UPSTREAM,OBSERVED,200,,0.000450,2150,false"),
                List.of("D7,R7,1,OBSERVED,200,2100,50,0.000450,OBSERVED"));
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("settled_cost_differs_from_attempt")).isZero();
        assertThat(report.count("observed_call_cost_unexpected")).isEqualTo(1);
    }

    @Test
    @DisplayName("MIXED: the single-cohort soak's own cohort codes are not held to mixed-workload rules")
    void singleCohortSoakCodesAreNotJudgedAsMixed(@TempDir Path dir) throws IOException {
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        write(dir.resolve("client-outcomes.csv"), SOAK_HEADER,
                List.of("lts-r-rep-A-1,rep,MEASURED,A,1,5,200,(none),yes,HIT-L1,0,no,no,60,1,0,0"));
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER,
                List.of("E1,R1,lts-r-rep-A-1,,CACHE,OBSERVED,200,,0.000000,75,true"));
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER, List.of());

        Reconciler.Report report = reconcileMixed(dir);
        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.population("cohort_hit_requests")).isZero();
    }

    // ---------------------------------------------------------------- review reproductions (16 September)

    @Test
    @DisplayName("REVIEW: a served 200 whose charged attempt reached the provider but was never settled FAILS")
    void aServedRequestWithNoSettlementAnywhereFails(@TempDir Path dir) throws IOException {
        // Client got 200; the provider has the receipt; the attempt carries a charge; no ledger row and no pending
        // journal record. The previous version exited 0 with NO RULE VIOLATIONS.
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-9,FAULT,CAPPED,A,1700000000009,40,200,(none),yes"),
                List.of(LEDGER_OK),
                List.of(DISPATCH_OK, "D9,R9,1,OBSERVED,200,100,20,0.000100,OBSERVED"));
        receipts(dir, "D1", "D9");

        Reconciler.Report report = Reconciler.reconcile(dir, true, 150000);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.verdict()).isEqualTo("RULES BROKEN");
        assertThat(report.count("served_request_without_settlement")).isEqualTo(1);
        assertThat(report.count("attempt_without_settlement")).isEqualTo(1);
    }

    @Test
    @DisplayName("REVIEW: a ledger charge that disagrees with its observed attempt FAILS")
    void aSettledCostThatDisagreesWithItsAttemptFails(@TempDir Path dir) throws IOException {
        // The attempt observed 0.000100; the row settling it recorded 0.000001. Previously exit 0.
        evidence(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000001,120,false"),
                List.of(DISPATCH_OK));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("settled_cost_differs_from_attempt")).isEqualTo(1);
        assertThat(report.keys("settled_cost_differs_from_attempt").get(0))
                .contains("ledger=0.000001").contains("attempt=0.000100");
    }

    @Test
    @DisplayName("REVIEW: an unidentified OBSERVED charge with no seed evidence is NOT written off as seed")
    void anUnidentifiedChargeWithoutSeedEvidenceFails(@TempDir Path dir) throws IOException {
        // No request id, no status, no attempt - and no seed marker or manifest. Missing metadata is not
        // provenance: the previous classifier called this seed, excluded its cost and passed.
        evidenceAt(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN,
                        "E9,,,,UPSTREAM,OBSERVED,,,0.000035,75,false," + IN_RUN),
                List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, RUN_START);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.verdict()).isEqualTo("UNEXPLAINED GAPS");
        assertThat(report.count("unidentified_ledger_row")).isEqualTo(1);
        assertThat(report.count("seeded_ledger_row")).isZero();
        assertThat(report.money("ledger_spend_unidentified")).isEqualByComparingTo(new BigDecimal("0.000035"));
        assertThat(report.money("ledger_spend_observed")).isEqualByComparingTo(new BigDecimal("0.000100"));
    }

    @Test
    @DisplayName("REVIEW: a CSV whose first record is psql's BEGIN status line is refused, not read as a header")
    void aCommandStatusLineIsNotAHeader(@TempDir Path dir) throws IOException {
        // What `psql -At -c "begin; set transaction snapshot ...; copy ..."` produced without -q.
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(dir.resolve("capture").resolve("usage_events.csv"),
                "BEGIN\nSET\n" + LEDGER_HEADER + "\n" + LEDGER_OK + "\n");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.verdict()).isEqualTo("INCOMPLETE");
        assertThat(report.inputProblems()).anyMatch(p -> p.contains("usage_events.csv has no column"));
        // Refused means NOT READ: parsed against the "BEGIN" header, the SET line would become a ledger row and feed
        // every category below the verdict with rows that do not exist (a mutation keeping only the message survived).
        assertThat(report.population("ledger_rows")).as("a refused file contributes no rows").isZero();
    }

    // ---------------------------------------------------------------- settlement relationships

    @Test
    @DisplayName("retries and fallback hops share one ledger row and still qualify")
    void retriesAndFallbacksAreNormal(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK),
                List.of("D0,R1,1,UNKNOWN,,,,,UNKNOWN",
                        "D2,R1,2,ERROR_RESPONSE,503,10,0,0.000000,OBSERVED",
                        DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("request_with_multiple_attempts")).isEqualTo(1);
        assertThat(report.count("attempt_without_settlement")).isZero();
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a NOT_SENT attempt owes the ledger nothing and still qualifies")
    void aProvenUnsentAttemptIsNotAMissingSettlement(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK, "D9,R9,1,NOT_SENT,,,,,UNKNOWN"));
        assertThat(Reconciler.reconcile(dir).qualifies()).isTrue();
    }

    @Test
    @DisplayName("a charge for an attempt proven NOT_SENT fails")
    void aChargeForANotSentAttemptFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D1,R1,1,NOT_SENT,,,,,UNKNOWN"));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("charged_for_not_sent_attempt")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("an OBSERVED charge settling an UNKNOWN attempt fails")
    void anObservedChargeForAnUnobservedAttemptFails(@TempDir Path dir) throws IOException {
        // Nothing was observed for that attempt; an unsettled stream is recorded ESTIMATED, not OBSERVED.
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D1,R1,1,UNKNOWN,,,,,UNKNOWN"));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("observed_charge_for_unobserved_attempt")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("an UPSTREAM row naming another request's attempt fails")
    void aSettlementOfAnotherRequestsAttemptFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D1,R7,1,OBSERVED,200,100,20,0.000100,OBSERVED"));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("settlement_names_another_requests_attempt")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("two UPSTREAM rows settling one attempt fails")
    void duplicateSettlementFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-2,FAULT,CAPPED,A,1700000000001,44,200,(none),yes"),
                List.of(LEDGER_OK, "E2,R1,ltc-cap-A-2,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false"),
                List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("duplicate_settlement")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("a COALESCED follower referencing the leader's attempt is not a duplicate and qualifies")
    void coalescedFollowersAreNotDuplicateSettlements(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-2,FAULT,CAPPED,A,1700000000001,44,200,(none),yes"),
                List.of(LEDGER_OK, "E2,R2,ltc-cap-A-2,D1,COALESCED,OBSERVED,200,,0.000000,120,false"),
                List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("duplicate_settlement")).isZero();
        assertThat(report.count("attempt_referenced_by_several_rows")).isEqualTo(1);
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a COALESCED row that charged provider spend fails")
    void aChargedCoalescedRowFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-2,FAULT,CAPPED,A,1700000000001,44,200,(none),yes"),
                List.of(LEDGER_OK, "E2,R2,ltc-cap-A-2,D1,COALESCED,OBSERVED,200,,0.000700,120,false"),
                List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("coalesced_row_charged_provider_spend")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("an unsettled row refunded to zero fails")
    void anUnsettledRowRefundedToZeroFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,ESTIMATED,200,settlement_unavailable,0.000000,0,false"),
                List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("unsettled_row_refunded_to_zero")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    // ---------------------------------------------------------------- client-side expectations

    @Test
    @DisplayName("a request shed at intake before admission writes no row, by design, and qualifies")
    void aRequestShedBeforeAdmissionQualifies(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-3,FAULT,CAPPED,A,1700000000003,2,503,overloaded,yes"),
                List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("refused_before_admission")).isEqualTo(1);
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a refusal that is NOT a documented pre-admission shed, with no row, fails")
    void aRefusalThatShouldHaveWrittenARowFails(@TempDir Path dir) throws IOException {
        // budget_unverifiable refusals write a failure row; a missing one is unexplained.
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-3,FAULT,CAPPED,A,1700000000003,2,503,budget_unverifiable,yes"),
                List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("client_request_without_settlement")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("a served request whose settlement is still durably in a journal is deferred and qualifies")
    void aServedRequestSettledInTheJournalQualifies(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-9,FAULT,CAPPED,A,1700000000009,40,200,(none),yes"),
                List.of(LEDGER_OK),
                List.of(DISPATCH_OK, "D9,R9,1,OBSERVED,200,100,20,0.000100,OBSERVED"));
        Files.writeString(journal(dir, "8081").resolve("R9.json"), pendingSettlement("R9", "ltc-cap-A-9", "D9", "0.000100"));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("client_settlement_deferred")).isEqualTo(1);
        assertThat(report.count("attempt_settlement_deferred")).isEqualTo(1);
        assertThat(report.population("settled_pairs_matching")).as("the pending settlement is judged against its attempt").isEqualTo(2);
        assertThat(report.qualifies()).isTrue();
    }

    /** A request settlement record as UsageJournal writes it: every column a committed row carries. */
    static String pendingSettlement(String request, String client, String attempt, String cost) {
        return "{\"eventId\":\"" + request + "\",\"requestId\":\"" + request + "\",\"clientRequestId\":\"" + client
                + "\",\"attemptId\":\"" + attempt + "\",\"origin\":\"UPSTREAM\",\"usageProvenance\":\"OBSERVED\","
                + "\"status\":200,\"errorType\":null,\"costUsd\":" + cost + ",\"totalTokens\":120,\"cacheHit\":false}";
    }

    // ---------------------------------------------------------------- pending records are judged, not just counted

    @Test
    @DisplayName("PENDING: a journaled settlement charging ZERO for an OBSERVED attempt fails, exactly as a committed row would")
    void aPendingSettlementChargingZeroFails(@TempDir Path dir) throws IOException {
        // Client got 200; the attempt is OBSERVED at 0.000100; the only settlement is a journal record charging 0.
        // The previous reader saw a matching identity, called it deferred and passed.
        evidence(dir, List.of(CLIENT_OK), List.of(), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8080").resolve("R1.json"), pendingSettlement("R1", "ltc-cap-A-1", "D1", "0"));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.verdict()).isEqualTo("RULES BROKEN");
        assertThat(report.count("settled_cost_differs_from_attempt")).isEqualTo(1);
        assertThat(report.keys("settled_cost_differs_from_attempt").get(0)).contains("ledger=0").contains("attempt=0.000100");
    }

    @Test
    @DisplayName("PENDING: a journaled settlement charging 99 for an OBSERVED attempt costing 0.000100 fails")
    void aPendingSettlementChargingNinetyNineFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8080").resolve("R1.json"), pendingSettlement("R1", "ltc-cap-A-1", "D1", "99"));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("settled_cost_differs_from_attempt")).isEqualTo(1);
    }

    @Test
    @DisplayName("PENDING: the same record with the correct charge is deferred and qualifies")
    void aPendingSettlementWithTheCorrectChargeQualifies(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8080").resolve("R1.json"), pendingSettlement("R1", "ltc-cap-A-1", "D1", "0.000100"));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.count("client_settlement_deferred")).isEqualTo(1);
        assertThat(report.count("deferred_request_settlement")).isEqualTo(1);
        assertThat(report.population("settled_pairs_matching")).isEqualTo(1);
        assertThat(report.population("journal_pending_settlements")).isEqualTo(1);
        assertThat(report.money("journal_deferred_cost")).isEqualByComparingTo(new BigDecimal("0.000100"));
        assertThat(report.money("ledger_spend_observed")).as("deferred spend is not committed spend").isZero();
    }

    @Test
    @DisplayName("PENDING: a journaled row breaking a row rule fails (UNKNOWN provenance charged)")
    void aPendingRowBreakingARowRuleFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8080").resolve("R1.json"),
                pendingSettlement("R1", "ltc-cap-A-1", "D1", "0.000100").replace("\"usageProvenance\":\"OBSERVED\"", "\"usageProvenance\":\"UNKNOWN\""));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("unknown_provenance_row_charged")).isEqualTo(1);
    }

    @Test
    @DisplayName("PENDING: a journaled dispatch settlement is judged by the dispatch rules and the charging rules")
    void aPendingDispatchIsJudgedLikeACommittedOne(@TempDir Path dir) throws IOException {
        // The serving send's settlement is still in the journal; the row is committed and charges 0.000100. The record
        // says the send was OBSERVED at 0.000300: the same cost disagreement a committed dispatch would fail on.
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of());
        Files.writeString(journal(dir, "8080").resolve("R1.D1.dispatch.json"),
                "{\"dispatchId\":\"D1\",\"requestId\":\"R1\",\"sequenceNo\":1,\"outcome\":\"OBSERVED\",\"httpStatus\":200,"
                        + "\"promptTokens\":100,\"completionTokens\":20,\"costUsd\":0.000300,\"usageProvenance\":\"OBSERVED\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("ledger_row_attempt_deferred")).as("still reported as deferred").isEqualTo(1);
        assertThat(report.count("settled_cost_differs_from_attempt")).isEqualTo(1);

        // And an UNKNOWN dispatch record carrying usage breaks a dispatch rule.
        Files.writeString(journal(dir, "8080").resolve("R1.D1.dispatch.json"),
                "{\"dispatchId\":\"D1\",\"requestId\":\"R1\",\"outcome\":\"UNKNOWN\",\"promptTokens\":100,\"costUsd\":0.000100}");
        assertThat(Reconciler.reconcile(dir).count("unknown_dispatch_carries_usage")).isEqualTo(1);
    }

    @Test
    @DisplayName("PENDING: pending dispatches count as attempts - one with no settlement anywhere fails")
    void aPendingDispatchWithoutAnySettlementFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8081").resolve("R7.D7.dispatch.json"),
                "{\"dispatchId\":\"D7\",\"requestId\":\"R7\",\"outcome\":\"OBSERVED\",\"costUsd\":0.000100,\"usageProvenance\":\"OBSERVED\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("attempt_without_settlement")).isEqualTo(1);
    }

    @Test
    @DisplayName("COMMITTED: a journal record whose content disagrees with its committed row fails - a matching id is not enough")
    void aCommittedRecordWhoseContentDisagreesFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8080").resolve("E1.json"),
                "{\"eventId\":\"E1\",\"requestId\":\"R1\",\"attemptId\":\"D1\",\"usageProvenance\":\"OBSERVED\",\"costUsd\":0.000001}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("journal_record_conflicts_with_committed_row")).isEqualTo(1);
        assertThat(report.keys("journal_record_conflicts_with_committed_row").get(0)).contains("cost_usd");
        assertThat(report.count("journal_record_already_committed")).isZero();

        // The dispatch side too: the committed dispatch is OBSERVED; its leftover record says ESTIMATED.
        Files.delete(dir.resolve("capture").resolve("journal-8080").resolve("E1.json"));
        Files.writeString(journal(dir, "8080").resolve("R1.D1.dispatch.json"),
                "{\"dispatchId\":\"D1\",\"requestId\":\"R1\",\"outcome\":\"ESTIMATED\",\"costUsd\":0.000100}");
        Reconciler.Report again = Reconciler.reconcile(dir);
        assertThat(again.qualifies()).isFalse();
        assertThat(again.keys("journal_record_conflicts_with_committed_row").get(0)).contains("outcome");
    }

    @Test
    @DisplayName("REPLICAS: conflicting copies of one settlement in two journals fail; identical copies are a note")
    void conflictingCopiesAcrossReplicasFail(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-9,FAULT,CAPPED,A,1700000000009,40,200,(none),yes"),
                List.of(LEDGER_OK), List.of(DISPATCH_OK, "D9,R9,1,OBSERVED,200,100,20,0.000100,OBSERVED"));
        Files.writeString(journal(dir, "8080").resolve("R9.json"), pendingSettlement("R9", "ltc-cap-A-9", "D9", "0.000100"));
        Files.writeString(journal(dir, "8081").resolve("R9.json"), pendingSettlement("R9", "ltc-cap-A-9", "D9", "0.000200"));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("journal_records_conflict")).isEqualTo(1);
        assertThat(report.keys("journal_records_conflict").get(0)).contains("journal-8081").contains("cost_usd");

        Files.writeString(journal(dir, "8081").resolve("R9.json"), pendingSettlement("R9", "ltc-cap-A-9", "D9", "0.000100"));
        Reconciler.Report identical = Reconciler.reconcile(dir);
        assertThat(identical.verdict()).isEqualTo("RECONCILED");
        assertThat(identical.count("journal_record_repeated")).isEqualTo(1);
        assertThat(identical.count("duplicate_settlement")).as("one settlement, not two").isZero();
        assertThat(identical.population("journal_pending_settlements")).isEqualTo(1);
    }

    @Test
    @DisplayName("INTENTS: an intent is an interrupted settlement, reported apart from a deferred one, and never a charge")
    void intentsAreKeptApartFromSettlements(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-9,FAULT,CAPPED,A,1700000000009,40,200,(none),yes"),
                List.of(LEDGER_OK), List.of(DISPATCH_OK, "D9,R9,1,OBSERVED,200,100,20,0.000100,OBSERVED"));
        Files.writeString(journal(dir, "8080").resolve("R9.intent"),
                "{\"eventId\":\"R9\",\"requestId\":\"R9\",\"clientRequestId\":\"ltc-cap-A-9\",\"origin\":\"UPSTREAM\",\"usageProvenance\":\"UNKNOWN\",\"costUsd\":0}");
        Files.writeString(journal(dir, "8080").resolve("R9.D9.dispatch.intent"),
                "{\"dispatchId\":\"D9\",\"requestId\":\"R9\",\"outcome\":\"UNKNOWN\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("client_settlement_interrupted")).isEqualTo(1);
        assertThat(report.count("client_settlement_deferred")).isZero();
        assertThat(report.count("attempt_settlement_interrupted")).isEqualTo(1);
        assertThat(report.count("attempt_settlement_deferred")).isZero();
        assertThat(report.count("journal_unsettled_intent")).isEqualTo(2);
        assertThat(report.population("journal_pending_settlements")).as("an intent is not a settlement").isZero();
        assertThat(report.money("journal_deferred_cost")).isZero();
        assertThat(report.qualifies()).as("documented crash recovery: a 503 accounting_interrupted row and an UNKNOWN send").isTrue();
    }

    @Test
    @DisplayName("PENDING: retries, coalesced followers and estimates stay legitimate in the journal")
    void legitimateShapesStayLegitimateWhenPending(@TempDir Path dir) throws IOException {
        // A retried request: attempt D2 failed with an error response, D1 served; the settlement names D1 and waits in the
        // journal. A coalesced follower's settlement is pending too, uncharged, naming the leader's attempt.
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-3,FAULT,CAPPED,A,1700000000003,44,200,(none),yes"),
                List.of(),
                List.of(DISPATCH_OK, "D2,R1,2,ERROR_RESPONSE,503,10,0,0.000000,OBSERVED"));
        Files.writeString(journal(dir, "8080").resolve("R1.json"), pendingSettlement("R1", "ltc-cap-A-1", "D1", "0.000100"));
        Files.writeString(journal(dir, "8080").resolve("R3.json"),
                pendingSettlement("R3", "ltc-cap-A-3", "D1", "0").replace("\"origin\":\"UPSTREAM\"", "\"origin\":\"COALESCED\""));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.count("request_with_multiple_attempts")).isEqualTo(1);
        assertThat(report.count("duplicate_settlement")).isZero();
        assertThat(report.count("client_settlement_deferred")).isEqualTo(2);
    }

    @Test
    @DisplayName("a response that did not echo the correlation id fails; no response to echo does not")
    void aMissingEchoOnAResponseFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of("ltc-cap-A-1,FAULT,CAPPED,A,1700000000000,42,200,(none),no"),
                List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("client_id_not_echoed")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("an abandoned client whose OBSERVED attempt was charged is recorded and qualifies")
    void anAbandonedClientWithAChargedAttemptQualifies(@TempDir Path dir) throws IOException {
        evidence(dir,
                List.of("ltc-cap-A-5,FAULT,CAPPED,A,1700000000000,30001,-1,HttpTimeoutException,no"),
                List.of("E5,R5,ltc-cap-A-5,D5,UPSTREAM,ESTIMATED,200,settlement_unavailable,0.000050,100,false"),
                List.of("D5,R5,1,OBSERVED,200,100,0,0.000050,OBSERVED"));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("abandoned_client_with_charged_attempt")).isEqualTo(1);
        assertThat(report.count("client_id_not_echoed_no_response")).isEqualTo(1);
        assertThat(report.count("client_id_not_echoed")).isZero();
        assertThat(report.qualifies()).isTrue();
    }

    // ---------------------------------------------------------------- journals: contents, not filenames

    @Test
    @DisplayName("a settled dispatch still in the journal is deferred and qualifies")
    void aDeferredReplayQualifies(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Path journal = journal(dir, "8080");
        Files.writeString(journal.resolve("R1.D7.dispatch.json"),
                "{\"dispatchId\":\"D7\",\"requestId\":\"R1\",\"outcome\":\"OBSERVED\",\"costUsd\":\"0.000300\"}");
        Files.writeString(journal.resolve("journal.lock"), "");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("deferred_dispatch_settlement")).isEqualTo(1);
        assertThat(report.money("journal_deferred_cost")).isEqualByComparingTo(new BigDecimal("0.000300"));
        assertThat(report.keys("journal_pending_record")).noneMatch(k -> k.contains("journal.lock"));
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a committed row whose journal file survives is the crash window, not double billing")
    void aCommittedRowWithALeftoverJournalFileQualifies(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Path journal = journal(dir, "8080");
        Files.writeString(journal.resolve("R1.D1.dispatch.json"),
                "{\"dispatchId\":\"D1\",\"requestId\":\"R1\",\"outcome\":\"OBSERVED\",\"costUsd\":\"0.000100\"}");
        Files.writeString(journal.resolve("E1.json"), "{\"eventId\":\"E1\",\"requestId\":\"R1\",\"costUsd\":\"0.000100\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_record_already_committed")).isEqualTo(2);
        assertThat(report.count("duplicate_settlement")).isZero();
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a ledger row naming an attempt whose dispatch record is still in the journal is deferred")
    void aRowWhoseDispatchIsInTheJournalQualifies(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of());
        Files.writeString(journal(dir, "8080").resolve("R1.D1.dispatch.json"),
                "{\"dispatchId\":\"D1\",\"requestId\":\"R1\",\"outcome\":\"OBSERVED\",\"costUsd\":\"0.000100\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("ledger_row_attempt_deferred")).isEqualTo(1);
        assertThat(report.count("ledger_row_names_unknown_attempt")).isZero();
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a ledger row naming an attempt found nowhere fails")
    void aRowNamingAnAttemptFoundNowhereFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D2,R2,1,NOT_SENT,,,,,UNKNOWN"));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("ledger_row_names_unknown_attempt")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("a record written under the request identity still matches its committed row")
    void requestIdentityAliasingIsHonoured(@TempDir Path dir) throws IOException {
        // UsageEvent.journalIdentity OVERWRITES eventId with the request id, so event_id == request_id in the
        // journal file AND in the usage_events column; the committed/deferred split holds.
        evidence(dir, List.of(CLIENT_OK),
                List.of("R1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false"),
                List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8080").resolve("R1.json"),
                "{\"eventId\":\"R1\",\"requestId\":\"R1\",\"costUsd\":\"0.000100\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_record_already_committed")).isEqualTo(1);
        assertThat(report.count("deferred_request_settlement")).isZero();
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("an intent record is unresolved and recovers as UNKNOWN; it does not fail by itself")
    void anIntentIsUnresolvedNotFree(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8081").resolve("R1.D3.dispatch.intent"),
                "{\"dispatchId\":\"D3\",\"requestId\":\"R1\",\"outcome\":\"UNKNOWN\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_unsettled_intent")).isEqualTo(1);
        assertThat(report.keys("journal_unsettled_intent").get(0)).contains("UNKNOWN");
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("an unreadable journal record fails")
    void anUnreadableJournalRecordFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8080").resolve("E8.json"), "this is not json{");
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_record_unreadable")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("a journal kept only as a manifest cannot establish settlement and fails")
    void aManifestAloneCannotEstablishSettlement(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(dir.resolve("capture").resolve("journal-8080.manifest"),
                "journal-8080: 1 entries\ntotal 8\ndrwxr-xr-x 2 root root 4096 Sep 16 13:00 .\n"
                        + "-rw-r--r-- 1 root root 512 Sep 16 13:00 E9.json\n");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_contents_not_captured")).isEqualTo(1);
        assertThat(report.count("deferred_request_settlement")).isZero();
        assertThat(report.qualifies()).isFalse();
    }

    // ---------------------------------------------------------------- the database's own invariants

    @Test
    @DisplayName("an UNKNOWN dispatch carrying usage fails")
    void unknownDispatchesCarryNoUsage(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK),
                List.of("D0,R1,1,UNKNOWN,,100,20,0.000100,UNKNOWN", DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("unknown_dispatch_carries_usage")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("an UNKNOWN retry is unresolved usage, not zero cost, and qualifies")
    void unknownAttemptsAreUnresolvedNotFree(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D0,R1,1,UNKNOWN,,,,,UNKNOWN", DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("attempt_usage_unresolved")).isEqualTo(1);
        assertThat(report.keys("attempt_usage_unresolved").get(0)).contains("may have been billed");
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a NOT_SENT dispatch carrying a response status fails")
    void notSentDispatchesCarryNothing(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D0,R1,1,NOT_SENT,500,,,,UNKNOWN", DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("not_sent_dispatch_carries_response_or_usage")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    // ---------------------------------------------------------------- provider receipts

    @Test
    @DisplayName("a NOT_SENT attempt with no provider receipt qualifies")
    void notSentNeedsNoReceipt(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK, "D2,R1,2,NOT_SENT,,,,,UNKNOWN"));
        receipts(dir, "D1");
        assertThat(Reconciler.reconcile(dir, true, 150000).qualifies()).isTrue();
    }

    @Test
    @DisplayName("an answered attempt absent from the provider's own journal fails")
    void anAnsweredAttemptWithoutAReceiptFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK),
                List.of("D0,R1,1,ERROR_RESPONSE,503,,,,UNKNOWN", DISPATCH_OK));
        receipts(dir, "D1");
        Reconciler.Report report = Reconciler.reconcile(dir, true, 150000);

        assertThat(report.count("answered_attempt_missing_receipt")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("an UNKNOWN attempt absent from receipts may never have arrived and qualifies")
    void anUnknownAttemptWithoutAReceiptQualifies(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D0,R1,1,UNKNOWN,,,,,UNKNOWN", DISPATCH_OK));
        receipts(dir, "D1");
        Reconciler.Report report = Reconciler.reconcile(dir, true, 150000);

        assertThat(report.count("unknown_attempt_not_received")).isEqualTo(1);
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a receipt naming a send the gateway never recorded fails")
    void aReceiptWithNoDispatchRowFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        receipts(dir, "D1", "DX");
        Reconciler.Report report = Reconciler.reconcile(dir, true, 150000);

        assertThat(report.keys("provider_requests_without_dispatch_row")).containsExactly("DX");
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("one dispatch id arriving twice at the provider fails")
    void duplicateDispatchIdsAtTheProviderFail(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        receipts(dir, "D1", "D1");
        Reconciler.Report report = Reconciler.reconcile(dir, true, 150000);

        assertThat(report.count("duplicate_dispatch_ids_at_provider")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("a receipt journal at its cap is truncated evidence and fails the fault profile")
    void truncatedReceiptsFailTheFaultProfile(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        receipts(dir, "D1", "D2");
        Reconciler.Report report = Reconciler.reconcile(dir, true, 2);

        assertThat(report.count("provider_receipts_truncated")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("absent receipts fail a profile that requires them and are a stated limit where it does not")
    void absentReceiptsFailOnlyWhereTheyAreRequired(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));

        Reconciler.Report required = Reconciler.reconcile(dir, true, 150000);
        assertThat(required.severityOf("provider_receipts_not_captured")).isEqualTo(Reconciler.VIOLATION);
        assertThat(required.qualifies()).isFalse();

        Reconciler.Report declared = Reconciler.reconcile(dir, false, 150000);
        assertThat(declared.severityOf("provider_receipts_not_captured")).isEqualTo(Reconciler.NOTE);
        assertThat(declared.count("answered_attempt_missing_receipt")).isZero();
        assertThat(declared.qualifies()).isTrue();
    }

    // ---------------------------------------------------------------- seed provenance

    @Test
    @DisplayName("a row carrying the explicit seed marker is excluded as seed and qualifies")
    void anExplicitlyMarkedSeedRowIsExcluded(@TempDir Path dir) throws IOException {
        evidenceWithIds(dir, List.of(CLIENT_OK),
                List.of("1,," + LEDGER_OK,
                        "2," + Reconciler.SEED_MARKER + ",E9,,,,UPSTREAM,OBSERVED,,,0.000035,75,false"),
                List.of(DISPATCH_OK));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("seeded_ledger_row")).isEqualTo(1);
        assertThat(report.money("ledger_spend_observed")).isEqualByComparingTo(new BigDecimal("0.000100"));
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a seed manifest's id boundary separates seed from run exactly and qualifies")
    void aSeedManifestBoundaryScopesTheRun(@TempDir Path dir) throws IOException {
        // Seed rows get created_at values up to the moment they were inserted, so a time boundary taken BEFORE
        // seeding completed cannot exclude them. An id boundary captured AFTER seeding completed can.
        evidenceWithIds(dir, List.of(CLIENT_OK),
                List.of("1," + Reconciler.SEED_MARKER + ",S1,,,,UPSTREAM,OBSERVED,,,0.000035,75,false",
                        "2," + Reconciler.SEED_MARKER + ",S2,,,,UPSTREAM,OBSERVED,,,0.000035,75,false",
                        "3,," + LEDGER_OK),
                List.of(DISPATCH_OK));
        seedManifest(dir, 2, 2);

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.inputProblems()).isEmpty();
        assertThat(report.population("ledger_rows_pre_existing")).isEqualTo(2);
        assertThat(report.population("ledger_rows")).isEqualTo(1);
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("an unmarked, unidentified row above the manifest boundary is NOT seed and fails")
    void anUnmarkedRowAboveTheBoundaryFails(@TempDir Path dir) throws IOException {
        evidenceWithIds(dir, List.of(CLIENT_OK),
                List.of("1," + Reconciler.SEED_MARKER + ",S1,,,,UPSTREAM,OBSERVED,,,0.000035,75,false",
                        "2,," + LEDGER_OK,
                        "3,,E9,,,,UPSTREAM,OBSERVED,,,0.000035,75,false"),
                List.of(DISPATCH_OK));
        seedManifest(dir, 1, 1);

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("unidentified_ledger_row")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("a manifest that does not match the marked rows is incomplete evidence")
    void aManifestThatDisagreesWithTheLedgerIsIncomplete(@TempDir Path dir) throws IOException {
        evidenceWithIds(dir, List.of(CLIENT_OK),
                List.of("1," + Reconciler.SEED_MARKER + ",S1,,,,UPSTREAM,OBSERVED,,,0.000035,75,false",
                        "2,," + LEDGER_OK,
                        "3," + Reconciler.SEED_MARKER + ",S3,,,,UPSTREAM,OBSERVED,,,0.000035,75,false"),
                List.of(DISPATCH_OK));
        seedManifest(dir, 3, 1);   // declares 3 rows, and a boundary that does not cover the marked row at id 3

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.inputProblems())
                .anyMatch(p -> p.contains("declares 3 rows"))
                .anyMatch(p -> p.contains("above the manifest's id boundary"));
        assertThat(report.verdict()).isEqualTo("INCOMPLETE");
    }

    @Test
    @DisplayName("one shared id cut keeps pre-seed traffic out of BOTH the ledger and the dispatches")
    void theSeedManifestCutsLedgerAndDispatchesTogether(@TempDir Path dir) throws IOException {
        sharedCutEvidence(dir);
        FaultScenario.writeSeedManifest(dir.resolve("seed-manifest.txt"), 1, 2, 1, "2026-09-16T14:36:18Z");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.inputProblems()).isEmpty();
        assertThat(report.population("ledger_rows_pre_existing")).isEqualTo(2);
        assertThat(report.population("provider_attempts_pre_existing")).isEqualTo(1);
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("without the shared dispatch cut, pre-seed traffic reads as an attempt with no settlement")
    void mismatchedCutsManufactureFalseGaps(@TempDir Path dir) throws IOException {
        // The negative control for the test above: the ledger is cut by id, the dispatches are not, so the pre-seed
        // attempt D0 stays in scope while its row does not. The shared cut exists to prevent exactly this.
        sharedCutEvidence(dir);
        FaultScenario.writeSeedManifest(dir.resolve("seed-manifest.txt"), 1, 2, -1, "2026-09-16T14:36:18Z");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.keys("attempt_without_settlement")).anyMatch(k -> k.startsWith("D0"));
        assertThat(report.qualifies()).isFalse();
    }

    /** Setup traffic before seeding (ledger id 1, dispatch id 1), the seed (ledger id 2), then the run. */
    private static void sharedCutEvidence(Path dir) throws IOException {
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        write(dir.resolve("client-outcomes.csv"), CLIENT_HEADER, List.of(CLIENT_OK));
        write(capture.resolve("usage_events.csv"), "id,trace_id," + LEDGER_HEADER, List.of(
                "1,,E0,R0,ltc-setup-0,D0,UPSTREAM,OBSERVED,200,,0.000100,120,false",
                "2," + Reconciler.SEED_MARKER + ",S1,,,,UPSTREAM,OBSERVED,,,0.000035,75,false",
                "3,," + LEDGER_OK));
        write(capture.resolve("provider_dispatches.csv"), "id," + DISPATCH_HEADER, List.of(
                "1,D0,R0,1,OBSERVED,200,100,20,0.000100,OBSERVED",
                "2," + DISPATCH_OK));
    }

    // ---------------------------------------------------------------- run scoping by time (no manifest)

    private static final String SEEDED = "2026-09-03 02:04:06.221189+00";
    private static final String IN_RUN = "2026-09-16 14:05:11.004411+00";
    private static final String RUN_START = "2026-09-16 14:03:46";

    @Test
    @DisplayName("rows before the run start are counted as pre-existing, not mixed in")
    void earlierRowsAreScopedOut(@TempDir Path dir) throws IOException {
        evidenceAt(dir, List.of(CLIENT_OK),
                List.of("E0,R0,,,UPSTREAM,OBSERVED,200,,0.700000,2000,false," + SEEDED,
                        "E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN),
                List.of("D0,R0,1,OBSERVED,200,100,20,0.700000,OBSERVED," + SEEDED,
                        "D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, RUN_START);

        assertThat(report.population("ledger_rows")).isEqualTo(1);
        assertThat(report.population("ledger_rows_pre_existing")).isEqualTo(1);
        assertThat(report.population("provider_attempts_pre_existing")).isEqualTo(1);
        assertThat(report.money("ledger_spend_observed")).isEqualByComparingTo(new BigDecimal("0.000100"));
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("an ISO run-start with a T separator scopes away the run's own same-day rows")
    void theSeparatorMismatchIsCaught(@TempDir Path dir) throws IOException {
        evidenceAt(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN),
                List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report wrong = Reconciler.reconcile(dir, false, 150000, "2026-09-16T14:03:46");
        assertThat(wrong.population("ledger_rows")).isZero();
        assertThat(wrong.qualifies()).as("the run's own traffic, scoped away, must not reconcile").isFalse();

        Reconciler.Report right = Reconciler.reconcile(dir, false, 150000, RUN_START);
        assertThat(right.population("ledger_rows")).isEqualTo(1);
        assertThat(right.qualifies()).isTrue();
    }

    @Test
    @DisplayName("a row with an unreadable timestamp is kept, named, and fails")
    void anUnreadableTimestampIsKeptAndFails(@TempDir Path dir) throws IOException {
        evidenceAt(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false,"),
                List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, RUN_START);

        assertThat(report.count("ledger_scope_unreadable")).isEqualTo(1);
        assertThat(report.population("ledger_rows")).as("kept, not dropped").isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    // ---------------------------------------------------------------- capture artefacts

    @Test
    @DisplayName("capture artefacts: complete, snapshotted and checksummed evidence qualifies")
    void completeCaptureArtefactsQualify(@TempDir Path dir) throws Exception {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        captureArtefacts(dir, "00000003-00000005-1", "COMPLETE", true);

        Reconciler.Report report = Reconciler.reconcile(dir, requiringCapture());

        assertThat(report.inputProblems()).isEmpty();
        assertThat(report.qualifies()).isTrue();
    }

    @Test
    @DisplayName("capture artefacts: no shared snapshot is incomplete evidence")
    void anUnsnapshottedCaptureIsIncomplete(@TempDir Path dir) throws Exception {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        captureArtefacts(dir, "NOT EXPORTED - the CSVs below are independently timed", "COMPLETE", true);

        Reconciler.Report report = Reconciler.reconcile(dir, requiringCapture());

        assertThat(report.inputProblems()).anyMatch(p -> p.contains("no shared snapshot"));
        assertThat(report.verdict()).isEqualTo("INCOMPLETE");
    }

    @Test
    @DisplayName("capture artefacts: an incomplete capture status is incomplete evidence")
    void anIncompleteCaptureStatusIsIncomplete(@TempDir Path dir) throws Exception {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        captureArtefacts(dir, "00000003-00000005-1", "INCOMPLETE: pg_dump;", true);

        Reconciler.Report report = Reconciler.reconcile(dir, requiringCapture());

        assertThat(report.inputProblems()).anyMatch(p -> p.contains("capture status is not COMPLETE"));
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("capture artefacts: a dump that does not match its checksum is incomplete evidence")
    void aDumpWithTheWrongChecksumIsIncomplete(@TempDir Path dir) throws Exception {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        captureArtefacts(dir, "00000003-00000005-1", "COMPLETE", false);

        Reconciler.Report report = Reconciler.reconcile(dir, requiringCapture());

        assertThat(report.inputProblems()).anyMatch(p -> p.contains("does not match its recorded sha256"));
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("capture artefacts: a missing manifest is incomplete evidence")
    void aMissingCaptureManifestIsIncomplete(@TempDir Path dir) throws Exception {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir, requiringCapture());

        assertThat(report.inputProblems()).anyMatch(p -> p.contains("manifest.txt is absent"));
        assertThat(report.qualifies()).isFalse();
    }

    // ---------------------------------------------------------------- inputs and parsing

    @Test
    @DisplayName("a missing input is reported, never treated as zero rows")
    void aMissingInputIsVisible(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.delete(dir.resolve("capture").resolve("provider_dispatches.csv"));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.inputProblems()).anyMatch(p -> p.contains("provider_dispatches.csv") && p.contains("not a count of zero"));
        assertThat(report.verdict()).isEqualTo("INCOMPLETE");
    }

    @Test
    @DisplayName("a missing expected column is reported rather than read as absent data")
    void aMissingColumnIsVisible(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(dir.resolve("capture").resolve("provider_dispatches.csv"),
                "dispatch_id,request_id,sequence_no,outcome\nD1,R1,1,OBSERVED\n");

        assertThat(Reconciler.reconcile(dir).inputProblems()).anyMatch(p -> p.contains("has no column 'cost_usd'"));
    }

    @Test
    @DisplayName("a malformed record is rejected rather than paired with the wrong columns")
    void aMalformedRecordIsRejected(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK, "E2,R2,short-row"), List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.inputProblems()).anyMatch(p -> p.contains("fields, header has"));
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("a trailing command tag after the data is a malformed record, not a row")
    void aTrailingCommandTagIsMalformed(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(dir.resolve("capture").resolve("usage_events.csv"),
                LEDGER_HEADER + "\n" + LEDGER_OK + "\nCOMMIT\n");

        assertThat(Reconciler.reconcile(dir).verdict()).isEqualTo("INCOMPLETE");
    }

    @Test
    @DisplayName("a quoted field holding a NEWLINE is one record, not two")
    void aQuotedNewlineDoesNotSplitTheRecord(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("embedded.csv");
        Files.writeString(file, "a,b,c\n1,\"line one\nline two\",3\n4,\"plain\",6\n");

        List<List<String>> records = new java.util.ArrayList<>();
        Reconciler.streamCsv(file, records::add);

        assertThat(records).hasSize(3);
        assertThat(records.get(1)).containsExactly("1", "line one\nline two", "3");
        assertThat(records.get(2)).containsExactly("4", "plain", "6");
    }

    @Test
    @DisplayName("refusing to retain an unbounded ledger is announced, not silently truncated")
    void refusingToRetainEverythingIsSaidOutLoud(@TempDir Path dir) throws IOException {
        int previous = Reconciler.MAX_RETAINED_ROWS;
        try {
            Reconciler.MAX_RETAINED_ROWS = 1;
            evidenceAt(dir, List.of(CLIENT_OK),
                    List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN,
                            "E2,R2,ltc-cap-A-2,D2,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN),
                    List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

            Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, "");

            assertThat(report.inputProblems()).anyMatch(p -> p.contains("more rows than this reader will retain"));
            assertThat(report.verdict()).isEqualTo("INCOMPLETE");
        } finally {
            Reconciler.MAX_RETAINED_ROWS = previous;
        }
    }

    @Test
    @DisplayName("a quoted field holding a comma does not shift every column after it")
    void quotedFieldsParseAsOneField() {
        List<List<String>> rows = Reconciler.parseCsv("a,b,c\n1,\"two, actually\",3\n4,\"he said \"\"hi\"\"\",6\n");

        assertThat(rows).hasSize(3);
        assertThat(rows.get(1)).containsExactly("1", "two, actually", "3");
        assertThat(rows.get(2)).containsExactly("4", "he said \"hi\"", "6");
    }

    @Test
    @DisplayName("the rendered report states its verdict rules and scope")
    void theReportStatesItsOwnRules(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        String text = Reconciler.render(dir, Reconciler.reconcile(dir, false, 150000), false);

        assertThat(text).contains("VIOLATION and UNEXPLAINED both fail qualification");
        assertThat(text).contains("POPULATIONS").contains("MONEY").contains("SCOPE");
        assertThat(text).contains("VERDICT RECONCILED");
    }

    // ---------------------------------------------------------------- fixture plumbing

    private static Reconciler.Options requiringCapture() {
        return new Reconciler.Options(false, 150000, "", true, Set.of("overloaded"));
    }

    private static void evidence(Path dir, List<String> clients, List<String> ledger, List<String> dispatches)
            throws IOException {
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        write(dir.resolve("client-outcomes.csv"), CLIENT_HEADER, clients);
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER, ledger);
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER, dispatches);
    }

    /** Fixtures carrying the timestamp columns time scoping filters on. */
    private static void evidenceAt(Path dir, List<String> clients, List<String> ledger, List<String> dispatches)
            throws IOException {
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        write(dir.resolve("client-outcomes.csv"), CLIENT_HEADER, clients);
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER + ",created_at", ledger);
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER + ",dispatched_at", dispatches);
    }

    /** Fixtures carrying id and trace_id, the columns seed provenance is established from. */
    private static void evidenceWithIds(Path dir, List<String> clients, List<String> ledger, List<String> dispatches)
            throws IOException {
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        write(dir.resolve("client-outcomes.csv"), CLIENT_HEADER, clients);
        write(capture.resolve("usage_events.csv"), "id,trace_id," + LEDGER_HEADER, ledger);
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER, dispatches);
    }

    /** Through the SHIPPED writer, so a drift between what the seed writes and what the reconciler reads fails here. */
    private static void seedManifest(Path dir, long rows, long maxId) throws IOException {
        FaultScenario.writeSeedManifest(dir.resolve("seed-manifest.txt"), rows, maxId, -1, "fixture");
    }

    private static void captureArtefacts(Path dir, String snapshot, String status, boolean checksumMatches)
            throws Exception {
        Path capture = dir.resolve("capture");
        Files.writeString(capture.resolve("manifest.txt"),
                "capture began 2026-09-16T14:00:00Z\n  snapshot: " + snapshot + "\n  usage_events: 1 rows\n"
                        + "capture status: " + status + "\n");
        byte[] dump = "PGDMP-fixture".getBytes();
        Files.write(capture.resolve("pointsman.dump"), dump);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(dump));
        Files.writeString(capture.resolve("pointsman.dump.sha256"),
                (checksumMatches ? hash : "0".repeat(64)) + "  pointsman.dump\n");
    }

    private static Path journal(Path dir, String replica) throws IOException {
        Path journal = dir.resolve("capture").resolve("journal-" + replica);
        Files.createDirectories(journal);
        return journal;
    }

    private static void receipts(Path dir, String... dispatchIds) throws IOException {
        StringBuilder json = new StringBuilder("{\"requests\":[");
        for (int i = 0; i < dispatchIds.length; i++) {
            if (i > 0) json.append(',');
            json.append("{\"request\":{\"headers\":{\"X-Pointsman-Dispatch-Id\":\"")
                    .append(dispatchIds[i]).append("\"}}}");
        }
        json.append("]}");
        Files.writeString(dir.resolve("capture").resolve("provider-receipts.json"), json.toString());
    }

    private static void write(Path path, String header, List<String> rows) throws IOException {
        StringBuilder text = new StringBuilder(header).append('\n');
        for (String row : rows) text.append(row).append('\n');
        Files.writeString(path, text.toString());
    }

    // ---------------------------------------------------------------- the reservation manifest (S3/S4a, U6)

    static final String RSV_HEADER = "counter_reservation_id,request_id,counter_key,generation,state,apply_state,settled_micros";
    static final String CHARGE_HEADER = "event_id,counter_reservation_id,counter_key,rule_id,bucket_id,micros,generation";

    private static void manifest(Path dir, List<String> reservations, List<String> charges) throws IOException {
        Path capture = dir.resolve("capture");
        write(capture.resolve("counter_reservation.csv"), RSV_HEADER, reservations);
        write(capture.resolve("usage_charges.csv"), CHARGE_HEADER, charges);
    }

    @Test
    @DisplayName("manifest: a settled request with its charges equal to the ledger cost, under its own event id, reconciles")
    void aConsistentManifestReconciles(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        manifest(dir, List.of("A1,R1,{t}:k1,1,SETTLED,LEGACY_APPLIED,100", "A2,R1,{t}:k2,1,SETTLED,APPLIED,100"),
                List.of("R1,A1,{t}:k1,rule,b,100,1", "R1,A2,{t}:k2,rule,b,100,1"));
        Reconciler.Report report = Reconciler.reconcile(dir);
        assertThat(report.inputProblems()).isEmpty();
        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.population("manifest_rows")).isEqualTo(2);
        assertThat(report.count("manifest_applied_operation")).isEqualTo(1);
        assertThat(report.count("manifest_legacy_terminal")).isEqualTo(1);
        assertThat(report.money("manifest_charges_{t}:k1")).isEqualByComparingTo(new BigDecimal("0.000100"));
    }

    @Test
    @DisplayName("manifest: absent tables are a note, never a zero")
    void anAbsentManifestIsNoted(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);
        assertThat(report.verdict()).isEqualTo("RECONCILED");
        assertThat(report.count("manifest_absent")).isEqualTo(1);
    }

    @Test
    @DisplayName("manifest: a charge that differs from the ledger cost breaks a rule")
    void aChargeThatDiffersFromTheLedgerFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        manifest(dir, List.of("A1,R1,{t}:k1,1,SETTLED,APPLIED,100"), List.of("R1,A1,{t}:k1,rule,b,99000000,1"));
        Reconciler.Report report = Reconciler.reconcile(dir);
        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("manifest_charge_amount_differs")).isEqualTo(1);
        assertThat(report.count("manifest_counter_sum_differs")).isEqualTo(1);
    }

    @Test
    @DisplayName("manifest: an undrained row, a remaining OWED operation and a PRESERVED one each break a rule")
    void undrainedOwedAndPreservedRowsFail(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        manifest(dir, List.of("A1,R1,{t}:k1,1,ADMITTED,,", "A2,R1,{t}:k2,1,SETTLED,OWED,100", "A3,R1,{t}:k3,1,SETTLED,PRESERVED,100"),
                List.of("R1,A2,{t}:k2,rule,b,100,1", "R1,A3,{t}:k3,rule,b,100,1"));
        Reconciler.Report report = Reconciler.reconcile(dir);
        assertThat(report.verdict()).isEqualTo("RULES BROKEN");
        assertThat(report.count("manifest_row_undrained")).isEqualTo(1);
        assertThat(report.count("manifest_owed_remaining")).isEqualTo(1);
        assertThat(report.count("manifest_preserved_operation")).isEqualTo(1);
    }

    @Test
    @DisplayName("manifest: a RELEASED row whose store release is pending or unresolved breaks a rule; a confirmed one does not")
    void anUnconfirmedReleaseFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Path capture = dir.resolve("capture");
        write(capture.resolve("counter_reservation.csv"), RSV_HEADER + ",apply_status",
                List.of("A1,R1,{t}:k1,1,RELEASED,,,release_pending", "A2,R1,{t}:k2,1,RELEASED,,,reserve_unresolved:marker_expired",
                        "A3,R1,{t}:k3,1,RELEASED,,,released"));
        write(capture.resolve("usage_charges.csv"), CHARGE_HEADER, List.of());
        Reconciler.Report report = Reconciler.reconcile(dir);
        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("manifest_release_unconfirmed")).isEqualTo(2);
    }

    @Test
    @DisplayName("manifest: a charge under an event id that is not the request's, or on another counter, breaks a rule")
    void aChargeUnderAnotherIdentityFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        manifest(dir, List.of("A1,R1,{t}:k1,1,SETTLED,APPLIED,100"), List.of("E9,A1,{t}:k9,rule,b,100,2"));
        Reconciler.Report report = Reconciler.reconcile(dir);
        assertThat(report.qualifies()).isFalse();
        assertThat(report.count("manifest_charge_event_not_request")).isEqualTo(1);
        assertThat(report.count("manifest_charge_counter_differs")).isEqualTo(1);
    }

    @Test
    @DisplayName("manifest: unresolved legacy work is an unexplained gap until a person explains it; an unknown apply state breaks a rule")
    void unresolvedLegacyWorkIsUnexplainedAndAnUnknownStateFails(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        manifest(dir, List.of("A1,R1,{t}:k1,1,SETTLED,LEGACY_UNKNOWN,100"), List.of("R1,A1,{t}:k1,rule,b,100,1"));
        assertThat(Reconciler.reconcile(dir).verdict()).isEqualTo("UNEXPLAINED GAPS");
        manifest(dir, List.of("A1,R1,{t}:k1,1,SETTLED,SOMETHING_NEW,100"), List.of("R1,A1,{t}:k1,rule,b,100,1"));
        Reconciler.Report report = Reconciler.reconcile(dir);
        assertThat(report.verdict()).isEqualTo("RULES BROKEN");
        assertThat(report.count("manifest_apply_state_undocumented")).isEqualTo(1);
    }

    @Test
    @DisplayName("MIXED: a CANCELLED client served from cache is explained, not a violation")
    void aCancelledClientServedFromCacheReconciles(@TempDir Path dir) throws IOException {
        // The client aborted before reading any header, so it reports no X-Cache, while the gateway had already
        // served it from cache and wrote the free row. The 19 September ingress run lost this race once in 81,004
        // requests and the run was judged RULES BROKEN for it.
        mixedEvidence(dir, List.of("lts-m-syc-B-8,syc,MEASURED,B,8,100,-1,client_abort,no,(absent),0,no,yes,60,8,0,0"),
                List.of("E8,R8,lts-m-syc-B-8,,CACHE,OBSERVED,200,,0.000000,75,true"), List.of());
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.count("cache_row_without_client_hit")).isZero();
        assertThat(report.count("cache_row_for_cancelled_client")).isEqualTo(1);
        assertThat(report.verdict()).isEqualTo("RECONCILED");
    }

    @Test
    @DisplayName("MIXED: a CANCELLED client whose cache row is CHARGED is still a violation")
    void aCancelledClientChargedForACacheRowFails(@TempDir Path dir) throws IOException {
        mixedEvidence(dir, List.of("lts-m-syc-B-8,syc,MEASURED,B,8,100,-1,client_abort,no,(absent),0,no,yes,60,8,0,0"),
                List.of("E8,R8,lts-m-syc-B-8,,CACHE,OBSERVED,200,,0.000100,75,true"), List.of());
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.count("cache_hit_not_settled_as_free_cache_row")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }

    @Test
    @DisplayName("a cache row for a client that did NOT cancel and did NOT hit is still a violation")
    void aCacheRowForAnUnexplainedClientStillFails(@TempDir Path dir) throws IOException {
        mixedEvidence(dir, List.of("lts-m-syn-B-9,syn,MEASURED,B,9,300,200,(none),yes,MISS,0,no,no,60,9,0,0"),
                List.of("E9,R9,lts-m-syn-B-9,,CACHE,OBSERVED,200,,0.000000,75,true"), List.of());
        Reconciler.Report report = reconcileMixed(dir);

        assertThat(report.count("cache_row_without_client_hit")).isEqualTo(1);
        assertThat(report.qualifies()).isFalse();
    }
}
