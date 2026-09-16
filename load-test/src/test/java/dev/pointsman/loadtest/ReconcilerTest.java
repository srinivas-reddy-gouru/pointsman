package dev.pointsman.loadtest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * NEGATIVE FIXTURES FOR THE RECONCILIATION.
 *
 * <p>A reconciliation that has only ever been shown to pass is not evidence when it passes - the reasoning that
 * put a deliberate positive control in the spend detector and built gate-selftest.sh. Every fixture below is a
 * shape the report MUST name, and several are shapes it must REFUSE to name: a coalesced delivery is not a
 * duplicate charge, a retry is not a missing row, a leftover journal file beside a committed row is not double
 * billing, and a NOT_SENT attempt is not a missing receipt. False findings discredit a report as fast as blind ones.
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

    // ---------------------------------------------------------------- green baseline

    @Test
    @DisplayName("consistent evidence produces no violations and nothing unmatched")
    void aCleanRunReconciles(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.inputProblems()).isEmpty();
        assertThat(report.total(Reconciler.VIOLATION)).isZero();
        assertThat(report.total(Reconciler.UNMATCHED)).isZero();
        assertThat(report.population("client_requests")).isEqualTo(1);
        assertThat(report.population("provider_attempts")).isEqualTo(1);
        assertThat(report.money("ledger_spend_observed")).isEqualByComparingTo(new BigDecimal("0.000100"));
    }

    // ---------------------------------------------------------------- settlement that never happened

    @Test
    @DisplayName("an attempt whose request has no ledger row is unaccounted, not declared lost money")
    void missingSettlementIsNamed(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK),
                List.of(DISPATCH_OK, "D9,R9,1,OBSERVED,200,100,20,0.000500,OBSERVED"));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("attempt_unaccounted_in_captured_evidence")).isEqualTo(1);
        assertThat(report.keys("attempt_unaccounted_in_captured_evidence").get(0)).contains("D9").contains("0.000500");
    }

    @Test
    @DisplayName("retries and fallback hops share one ledger row and are not missing settlements")
    void retriesAndFallbacksAreNormal(@TempDir Path dir) throws IOException {
        // Several physical attempts for ONE logical request is the documented shape of the ladder. Demanding a
        // row per attempt would report two findings for every retried request.
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK),
                List.of("D0,R1,1,UNKNOWN,,,,,UNKNOWN",
                        "D2,R1,2,ERROR_RESPONSE,503,10,0,0.000000,OBSERVED",
                        DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("attempt_unaccounted_in_captured_evidence")).isZero();
        assertThat(report.count("request_with_multiple_attempts")).isEqualTo(1);
        assertThat(report.total(Reconciler.VIOLATION)).isZero();
    }

    @Test
    @DisplayName("a NOT_SENT attempt owes the ledger nothing")
    void aProvenUnsentAttemptIsNotAMissingSettlement(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK),
                List.of(DISPATCH_OK, "D9,R9,1,NOT_SENT,,,,,UNKNOWN"));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("attempt_unaccounted_in_captured_evidence")).isZero();
        assertThat(report.total(Reconciler.VIOLATION)).isZero();
    }

    // ---------------------------------------------------------------- settlement that happened twice

    @Test
    @DisplayName("two UPSTREAM rows settling one attempt is a duplicate settlement")
    void duplicateSettlementIsNamed(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-2,FAULT,CAPPED,A,1700000000001,44,200,(none),yes"),
                List.of(LEDGER_OK, "E2,R1,ltc-cap-A-2,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false"),
                List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("duplicate_settlement")).isEqualTo(1);
        assertThat(report.hasViolations()).isTrue();
    }

    @Test
    @DisplayName("a COALESCED follower referencing the leader's attempt is NOT a duplicate settlement")
    void coalescedFollowersAreNotDuplicateSettlements(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-2,FAULT,CAPPED,A,1700000000001,44,200,(none),yes"),
                List.of(LEDGER_OK, "E2,R2,ltc-cap-A-2,D1,COALESCED,OBSERVED,200,,0.000000,120,false"),
                List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("duplicate_settlement")).isZero();
        assertThat(report.count("attempt_referenced_by_several_rows")).isEqualTo(1);
        assertThat(report.severityOf("attempt_referenced_by_several_rows")).isEqualTo(Reconciler.NOTE);
    }

    @Test
    @DisplayName("a COALESCED row that charged provider spend breaks the documented rule")
    void aChargedCoalescedRowIsAViolation(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK, "ltc-cap-A-2,FAULT,CAPPED,A,1700000000001,44,200,(none),yes"),
                List.of(LEDGER_OK, "E2,R2,ltc-cap-A-2,D1,COALESCED,OBSERVED,200,,0.000700,120,false"),
                List.of(DISPATCH_OK));
        assertThat(Reconciler.reconcile(dir).count("coalesced_row_charged_provider_spend")).isEqualTo(1);
    }

    // ---------------------------------------------------------------- journals: contents, not filenames

    @Test
    @DisplayName("a settled dispatch still in the journal is deferred, not a missing settlement")
    void aDeferredReplayIsDistinguishedFromALoss(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Path journal = journal(dir, "8080");
        Files.writeString(journal.resolve("R1.D7.dispatch.json"),
                "{\"dispatchId\":\"D7\",\"requestId\":\"R1\",\"outcome\":\"OBSERVED\",\"costUsd\":\"0.000300\"}");
        Files.writeString(journal.resolve("journal.lock"), "");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("deferred_dispatch_settlement")).isEqualTo(1);
        assertThat(report.money("journal_deferred_cost")).isEqualByComparingTo(new BigDecimal("0.000300"));
        assertThat(report.keys("journal_pending_record")).noneMatch(k -> k.contains("journal.lock"));
    }

    @Test
    @DisplayName("a committed row whose journal file survives is the crash window, not duplicate billing")
    void aCommittedRowWithALeftoverJournalFileIsNotDoubleBilling(@TempDir Path dir) throws IOException {
        // The database write committed and the unlink had not happened yet. Reporting this as a duplicate charge
        // would be a false accusation about money.
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Path journal = journal(dir, "8080");
        Files.writeString(journal.resolve("R1.D1.dispatch.json"),
                "{\"dispatchId\":\"D1\",\"requestId\":\"R1\",\"outcome\":\"OBSERVED\",\"costUsd\":\"0.000100\"}");
        Files.writeString(journal.resolve("E1.json"),
                "{\"eventId\":\"E1\",\"requestId\":\"R1\",\"costUsd\":\"0.000100\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_record_already_committed")).isEqualTo(2);
        assertThat(report.count("deferred_dispatch_settlement")).isZero();
        assertThat(report.count("duplicate_settlement")).isZero();
        assertThat(report.hasViolations()).isFalse();
    }

    @Test
    @DisplayName("an intent record is unresolved, and recovers as UNKNOWN rather than as free usage")
    void anIntentIsUnresolvedNotFree(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8081").resolve("R1.D3.dispatch.intent"),
                "{\"dispatchId\":\"D3\",\"requestId\":\"R1\",\"outcome\":\"UNKNOWN\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_unsettled_intent")).isEqualTo(1);
        assertThat(report.keys("journal_unsettled_intent").get(0)).contains("UNKNOWN");
    }

    @Test
    @DisplayName("a record written under the request identity still matches its committed row")
    void requestIdentityAliasingIsHonoured(@TempDir Path dir) throws IOException {
        // UsageJournal.journalIdentity OVERWRITES eventId with the request id, so a row carrying a request
        // identity has event_id == request_id in the journal file AND in the usage_events column - the same
        // field on the same object. The aliasing is symmetric, so the committed/deferred split still holds.
        // If journalIdentity ever stops aliasing, this fails instead of every committed record being reported
        // as a deferred settlement.
        evidence(dir, List.of(CLIENT_OK),
                List.of("R1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false"),
                List.of(DISPATCH_OK));
        Path journal = journal(dir, "8080");
        Files.writeString(journal.resolve("R1.json"),
                "{\"eventId\":\"R1\",\"requestId\":\"R1\",\"costUsd\":\"0.000100\"}");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_record_already_committed")).isEqualTo(1);
        assertThat(report.count("deferred_request_settlement")).isZero();
        assertThat(report.count("journal_record_unmatched")).isZero();
        assertThat(report.hasViolations()).isFalse();
    }

    @Test
    @DisplayName("an unreadable journal record is named, not skipped")
    void anUnreadableJournalRecordIsNamed(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(journal(dir, "8080").resolve("E8.json"), "this is not json{");

        assertThat(Reconciler.reconcile(dir).count("journal_record_unreadable")).isEqualTo(1);
    }

    @Test
    @DisplayName("a manifest without contents cannot establish settlement state and says so")
    void aManifestAloneCannotEstablishSettlement(@TempDir Path dir) throws IOException {
        // Filenames cannot carry usage, cost or commitment. Counting them and classifying nothing is the honest
        // outcome; inferring settlement from an ls listing is not.
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.writeString(dir.resolve("capture").resolve("journal-8080.manifest"),
                "journal-8080: 1 entries\ntotal 8\ndrwxr-xr-x 2 root root 4096 Sep 16 13:00 .\n"
                        + "-rw-r--r-- 1 root root 512 Sep 16 13:00 E9.json\n");

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_contents_not_captured")).isEqualTo(1);
        assertThat(report.count("journal_pending_record")).isEqualTo(1);
        assertThat(report.count("deferred_request_settlement")).isZero();
    }

    @Test
    @DisplayName("an uncaptured journal is reported as uncaptured, never as an empty one")
    void anAbsentJournalIsNotZeroPendingRecords(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("journal_not_captured")).isEqualTo(2);
        assertThat(report.keys("journal_not_captured").get(0)).contains("NOT a count of zero");
    }

    // ---------------------------------------------------------------- the abandoned client

    @Test
    @DisplayName("an abandoned client whose attempt was charged is recorded as legitimate, not as a fault")
    void anAbandonedClientWithACostIsRecordedNotFlagged(@TempDir Path dir) throws IOException {
        evidence(dir,
                List.of("ltc-cap-A-5,FAULT,CAPPED,A,1700000000000,30001,-1,HttpTimeoutException,no"),
                List.of("E5,R5,ltc-cap-A-5,D5,UPSTREAM,ESTIMATED,200,settlement_unavailable,0.000050,100,false"),
                List.of("D5,R5,1,OBSERVED,200,100,0,0.000050,OBSERVED"));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("abandoned_client_with_charged_attempt")).isEqualTo(1);
        assertThat(report.severityOf("abandoned_client_with_charged_attempt")).isEqualTo(Reconciler.NOTE);
        assertThat(report.hasViolations()).isFalse();
        assertThat(report.count("client_id_not_echoed")).isEqualTo(1);
    }

    @Test
    @DisplayName("an unsettled row refunded to zero breaks the documented charging rule")
    void anUnsettledRowMustNotBeRefundedToZero(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,ESTIMATED,200,settlement_unavailable,0.000000,0,false"),
                List.of(DISPATCH_OK));
        assertThat(Reconciler.reconcile(dir).count("unsettled_row_refunded_to_zero")).isEqualTo(1);
    }

    // ---------------------------------------------------------------- the database's own invariants

    @Test
    @DisplayName("an UNKNOWN dispatch carrying usage breaks V52")
    void unknownDispatchesCarryNoUsage(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D1,R1,1,UNKNOWN,,100,20,0.000100,UNKNOWN"));
        assertThat(Reconciler.reconcile(dir).count("unknown_dispatch_carries_usage")).isEqualTo(1);
    }

    @Test
    @DisplayName("an UNKNOWN attempt is unresolved usage, not zero cost")
    void unknownAttemptsAreUnresolvedNotFree(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D1,R1,1,UNKNOWN,,,,,UNKNOWN"));
        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.count("attempt_usage_unresolved")).isEqualTo(1);
        assertThat(report.keys("attempt_usage_unresolved").get(0)).contains("may have been billed");
        assertThat(report.hasViolations()).isFalse();
    }

    @Test
    @DisplayName("a NOT_SENT dispatch carrying a response status breaks V53")
    void notSentDispatchesCarryNothing(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of("D1,R1,1,NOT_SENT,500,,,,UNKNOWN"));
        assertThat(Reconciler.reconcile(dir).count("not_sent_dispatch_carries_response_or_usage")).isEqualTo(1);
    }

    // ---------------------------------------------------------------- provider receipts

    @Test
    @DisplayName("a NOT_SENT attempt with no provider receipt is not a finding")
    void notSentNeedsNoReceipt(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK),
                List.of(DISPATCH_OK, "D2,R1,2,NOT_SENT,,,,,UNKNOWN"));
        receipts(dir, "D1");

        Reconciler.Report report = Reconciler.reconcile(dir, true, 150000);

        assertThat(report.count("dispatch_rows_never_received_by_provider")).isZero();
        assertThat(report.hasViolations()).isFalse();
    }

    @Test
    @DisplayName("a receipt naming a send the gateway never recorded is unmatched")
    void aReceiptWithNoDispatchRowIsNamed(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        receipts(dir, "D1", "DX");

        Reconciler.Report report = Reconciler.reconcile(dir, true, 150000);

        assertThat(report.receiptsCaptured()).isTrue();
        assertThat(report.count("provider_requests_without_dispatch_row")).isEqualTo(1);
        assertThat(report.keys("provider_requests_without_dispatch_row")).containsExactly("DX");
    }

    @Test
    @DisplayName("one dispatch id arriving twice at the provider is a violation")
    void duplicateDispatchIdsAtTheProviderAreAViolation(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        receipts(dir, "D1", "D1");

        assertThat(Reconciler.reconcile(dir, true, 150000).count("duplicate_dispatch_ids_at_provider")).isEqualTo(1);
    }

    @Test
    @DisplayName("a receipt journal at its cap is truncated evidence and fails the fault profile")
    void truncatedReceiptsFailTheFaultProfile(@TempDir Path dir) throws IOException {
        // WireMock discards the OLDEST entries, so a full journal is not a record of what arrived.
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        receipts(dir, "D1", "D2");

        Reconciler.Report report = Reconciler.reconcile(dir, true, 2);

        assertThat(report.count("provider_receipts_truncated")).isEqualTo(1);
        assertThat(report.severityOf("provider_receipts_truncated")).isEqualTo(Reconciler.VIOLATION);
        assertThat(report.hasViolations()).isTrue();
    }

    @Test
    @DisplayName("absent receipts fail a profile that requires them and are a stated limit where it does not")
    void absentReceiptsFailOnlyWhereTheyAreRequired(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));

        Reconciler.Report required = Reconciler.reconcile(dir, true, 150000);
        assertThat(required.receiptsCaptured()).isFalse();
        assertThat(required.severityOf("provider_receipts_not_captured")).isEqualTo(Reconciler.VIOLATION);
        assertThat(required.hasViolations()).isTrue();

        Reconciler.Report declared = Reconciler.reconcile(dir, false, 150000);
        assertThat(declared.severityOf("provider_receipts_not_captured")).isEqualTo(Reconciler.NOTE);
        assertThat(declared.hasViolations()).isFalse();
        assertThat(declared.count("dispatch_rows_never_received_by_provider"))
                .as("with no receipts, no send may be declared unreceived")
                .isZero();
    }

    // ---------------------------------------------------------------- run scoping

    /** psql's own rendering: a space separator, microseconds, and a +00 offset. */
    private static final String SEEDED = "2026-09-03 02:04:06.221189+00";
    private static final String IN_RUN = "2026-09-16 14:05:11.004411+00";
    private static final String RUN_START = "2026-09-16 14:03:46";

    @Test
    @DisplayName("pre-existing rows are excluded from the run and counted, not silently mixed in")
    void seededHistoryIsScopedOut(@TempDir Path dir) throws IOException {
        evidenceAt(dir,
                List.of(CLIENT_OK),
                List.of("E0,R0,,,UPSTREAM,OBSERVED,200,,0.700000,2000,false," + SEEDED,
                        "E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN),
                List.of("D0,R0,1,OBSERVED,200,100,20,0.700000,OBSERVED," + SEEDED,
                        "D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, RUN_START);

        assertThat(report.population("ledger_rows")).isEqualTo(1);
        assertThat(report.population("ledger_rows_pre_existing")).isEqualTo(1);
        assertThat(report.population("provider_attempts")).isEqualTo(1);
        assertThat(report.population("provider_attempts_pre_existing")).isEqualTo(1);
        // The seed's 0.70 must not appear in this run's spend - that subtraction by hand is the mistake.
        assertThat(report.money("ledger_spend_observed")).isEqualByComparingTo(new BigDecimal("0.000100"));
        assertThat(report.total(Reconciler.VIOLATION)).isZero();
    }

    @Test
    @DisplayName("an ISO run-start with a T separator scopes away the run's own rows")
    void theSeparatorMismatchIsCaught(@TempDir Path dir) throws IOException {
        // facts.txt records 2026-09-16T14:03:46Z; psql renders 2026-09-16 14:03:46...; the comparison is
        // lexicographic. At the separator ' ' (0x20) sorts BEFORE 'T' (0x54), so a row from the start DATE is
        // judged earlier than the start and thrown out as pre-existing: the run scopes away its own traffic and
        // reports an empty run against a full ledger. Earlier days are unaffected, which is what makes it easy
        // to miss - it only misfires on the day the run happens, which is every day it runs.
        // The fixture therefore uses a SAME-DAY row: a seeded row from another day cannot tell the forms apart.
        evidenceAt(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN),
                List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report wrong = Reconciler.reconcile(dir, false, 150000, "2026-09-16T14:03:46");
        assertThat(wrong.population("ledger_rows"))
                .as("the T-separated form discards this run's own rows")
                .isZero();
        assertThat(wrong.population("ledger_rows_pre_existing")).isEqualTo(1);

        Reconciler.Report right = Reconciler.reconcile(dir, false, 150000, RUN_START);
        assertThat(right.population("ledger_rows")).isEqualTo(1);
        assertThat(right.population("ledger_rows_pre_existing")).isZero();
    }

    @Test
    @DisplayName("a row with an unreadable timestamp is kept and named, never dropped")
    void anUnreadableTimestampDoesNotShrinkThePopulation(@TempDir Path dir) throws IOException {
        evidenceAt(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false,"),
                List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, RUN_START);

        assertThat(report.count("ledger_timestamp_unreadable")).isEqualTo(1);
        assertThat(report.population("ledger_rows")).as("kept, not dropped").isEqualTo(1);
        assertThat(report.count("client_request_with_no_ledger_row")).isZero();
    }

    @Test
    @DisplayName("with no run start given, every retained row is counted as before")
    void noScopeKeepsEverything(@TempDir Path dir) throws IOException {
        evidenceAt(dir, List.of(CLIENT_OK),
                List.of("E0,R0,,,UPSTREAM,OBSERVED,200,,0.700000,2000,false," + SEEDED,
                        "E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN),
                List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, "");

        assertThat(report.population("ledger_rows")).isEqualTo(2);
        assertThat(report.population("ledger_rows_pre_existing")).isZero();
        assertThat(report.count("ledger_timestamp_unreadable")).isZero();
    }

    @Test
    @DisplayName("seeded rows inside the window are named as seed, not counted as this run's spend")
    void seededRowsAreNotRunSpend(@TempDir Path dir) throws IOException {
        // The seed's created_at is date_trunc('month', now()) + random() * (now() - date_trunc('month', now())),
        // evaluated per batch while seeding runs for minutes AFTER the run starts - so a fraction of five
        // million synthetic rows land inside the measured window and NO timestamp boundary excludes them.
        // 462 of them did exactly that, and I filed it as a gateway accounting defect before measuring.
        evidenceAt(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN,
                        // seeded: no request_id, no status, no attempt_id - never served
                        "E9,,,,UPSTREAM,OBSERVED,,,0.000035,75,false," + IN_RUN),
                List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, RUN_START);

        assertThat(report.count("seeded_ledger_row")).isEqualTo(1);
        assertThat(report.count("ledger_row_without_client_request_id")).isZero();
        assertThat(report.money("ledger_spend_observed"))
                .as("the seed's 0.000035 must not appear in this run's spend")
                .isEqualByComparingTo(new BigDecimal("0.000100"));
        assertThat(report.hasViolations()).isFalse();
    }

    @Test
    @DisplayName("an unidentified row that WAS served is still reported, not written off as seed")
    void aServedRowWithoutAClientIdIsStillReported(@TempDir Path dir) throws IOException {
        // The seed test above must not become a blanket amnesty. A row carrying a client STATUS was served by
        // something, so it stays in the reported category however little identity it has.
        evidenceAt(dir, List.of(CLIENT_OK),
                List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN,
                        "E8,,,,UPSTREAM,OBSERVED,200,,0.000070,75,false," + IN_RUN),
                List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

        Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, RUN_START);

        assertThat(report.count("ledger_row_without_client_request_id")).isEqualTo(1);
        assertThat(report.count("seeded_ledger_row")).isZero();
        assertThat(report.money("ledger_spend_observed"))
                .as("a served row's spend still counts")
                .isEqualByComparingTo(new BigDecimal("0.000170"));
    }

    // ---------------------------------------------------------------- inputs and parsing

    @Test
    @DisplayName("a missing input is reported, never treated as zero rows")
    void aMissingInputIsVisible(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        Files.delete(dir.resolve("capture").resolve("provider_dispatches.csv"));

        Reconciler.Report report = Reconciler.reconcile(dir);

        assertThat(report.inputProblems()).hasSize(1);
        assertThat(report.inputProblems().get(0)).contains("provider_dispatches.csv").contains("not a count of zero");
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

        assertThat(Reconciler.reconcile(dir).inputProblems())
                .anyMatch(p -> p.contains("fields, header has"));
    }

    @Test
    @DisplayName("a quoted field holding a NEWLINE is one record, not two")
    void aQuotedNewlineDoesNotSplitTheRecord(@TempDir Path dir) throws IOException {
        // psql quotes any field containing a comma, a quote OR a newline, so records are not lines. The reader
        // streams now, and a readLine loop would have split this record down the middle - silently turning one
        // row into two malformed ones.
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
        // The unscoped path over a seeded ledger is the one that died. It must now decline and say why, because
        // a report that quietly covers a fraction of the rows is worse than one that refuses.
        int previous = Reconciler.MAX_RETAINED_ROWS;
        try {
            Reconciler.MAX_RETAINED_ROWS = 1;
            evidenceAt(dir, List.of(CLIENT_OK),
                    List.of("E1,R1,ltc-cap-A-1,D1,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN,
                            "E2,R2,ltc-cap-A-2,D2,UPSTREAM,OBSERVED,200,,0.000100,120,false," + IN_RUN),
                    List.of("D1,R1,1,OBSERVED,200,100,20,0.000100,OBSERVED," + IN_RUN));

            Reconciler.Report report = Reconciler.reconcile(dir, false, 150000, "");

            assertThat(report.inputProblems())
                    .anyMatch(p -> p.contains("more rows than this reader will retain")
                            && p.contains("RECONCILE_SINCE"));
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
    @DisplayName("the rendered report states what it does not assert and whether receipts were required")
    void theReportStatesItsOwnLimits(@TempDir Path dir) throws IOException {
        evidence(dir, List.of(CLIENT_OK), List.of(LEDGER_OK), List.of(DISPATCH_OK));
        String text = Reconciler.render(dir, Reconciler.reconcile(dir, false, 150000), false);

        assertThat(text).contains("NOT asserted to equal client 2xx");
        assertThat(text).contains("POPULATIONS").contains("MONEY");
        assertThat(text).contains("unresolved, not zero cost");
        assertThat(text).contains("VERDICT NO RULE VIOLATIONS");
    }

    // ---------------------------------------------------------------- fixture plumbing

    private static void evidence(Path dir, List<String> clients, List<String> ledger, List<String> dispatches)
            throws IOException {
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        write(dir.resolve("client-outcomes.csv"), CLIENT_HEADER, clients);
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER, ledger);
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER, dispatches);
    }

    /** Fixtures carrying the timestamp columns run-scoping filters on. */
    private static void evidenceAt(Path dir, List<String> clients, List<String> ledger, List<String> dispatches)
            throws IOException {
        Path capture = dir.resolve("capture");
        Files.createDirectories(capture);
        write(dir.resolve("client-outcomes.csv"), CLIENT_HEADER, clients);
        write(capture.resolve("usage_events.csv"), LEDGER_HEADER + ",created_at", ledger);
        write(capture.resolve("provider_dispatches.csv"), DISPATCH_HEADER + ",dispatched_at", dispatches);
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
}
