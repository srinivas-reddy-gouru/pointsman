package dev.pointsman.loadtest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * THE SOAK'S CLIENT SIDE.
 *
 * <p>The fault profile got per-request client evidence first; a mixed soak needs the same or its cohorts are
 * unprovable. These drive the shipped {@link SoakScenario.OutcomeLog} and the shipped id minting - not copies.
 */
class SoakOutcomeLogTest {

    @BeforeEach
    @AfterEach
    void reset() {
        SoakScenario.OutcomeLog.close();
        SoakScenario.OutcomeLog.resetForTest();
    }

    @Test
    @DisplayName("the header names every column the reconciliation joins on, plus the cohort")
    void headerCarriesTheJoinKeyAndCohort() {
        assertThat(SoakScenario.OutcomeLog.HEADER_V1.split(",", -1))
                .containsExactly("client_request_id", "cohort", "phase", "replica", "started_at_ms",
                        "latency_ms", "http_status", "error_code", "id_echoed", "cache_header",
                        "stream_chunks", "stream_done", "cancelled", "prompt_chars",
                        "scheduled_at_ms", "scheduled_elapsed_ns", "started_elapsed_ns");
    }

    @Test
    @DisplayName("capture v2 appends gateway_request_id and moves no existing column")
    void captureV2AppendsTheGatewayIdentityLast() {
        assertThat(SoakScenario.OutcomeLog.HEADER).isEqualTo(SoakScenario.OutcomeLog.HEADER_V1 + ",gateway_request_id");
    }

    @Test
    @DisplayName("the recorded gateway id is the response's UUID, empty without one, 'invalid' when malformed")
    void theGatewayIdIsRecordedOnlyFromAWellFormedResponseHeader() {
        java.util.function.Function<java.util.Map<String, List<String>>, String> of = m ->
                SoakScenario.gatewayRequestId(java.net.http.HttpHeaders.of(m, (k, v) -> true));
        String id = java.util.UUID.randomUUID().toString();
        assertThat(of.apply(java.util.Map.of("X-Pointsman-Request-ID", List.of(id)))).isEqualTo(id);
        assertThat(of.apply(java.util.Map.of())).as("no response header: unjoinable, never synthesised").isEmpty();
        assertThat(SoakScenario.gatewayRequestId(null)).isEmpty();
        assertThat(of.apply(java.util.Map.of("X-Pointsman-Request-ID", List.of("req-1234")))).isEqualTo("invalid");
        assertThat(of.apply(java.util.Map.of("X-Pointsman-Request-ID", List.of("a,b")))).isEqualTo("invalid");
    }

    @Test
    @DisplayName("the minted id survives the correlation filter and is unique per cohort, replica and sequence")
    void theMintedIdIsAcceptableAndUnique() {
        List<String> ids = new ArrayList<>();
        for (String cohort : List.of("rep", "new")) {
            for (String replica : List.of("A", "B")) {
                for (long n : new long[] {0, 1, 2_880_000L}) {
                    String id = SoakScenario.clientRequestId(cohort, replica, n);
                    assertThat(id)
                            .as("an id outside this class is silently regenerated, breaking the join")
                            .matches("[A-Za-z0-9._-]{1,128}");
                    ids.add(id);
                }
            }
        }
        assertThat(ids).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("the id carries the run, so two runs sharing a directory cannot be confused")
    void theIdCarriesTheRun() {
        assertThat(SoakScenario.clientRequestId("new", "A", 1)).contains(SoakScenario.RUN_ID);
    }

    @Test
    @DisplayName("rows are written incrementally and counted, and the file closes complete")
    void rowsAreWrittenAndCounted(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("nested").resolve("client-outcomes.csv");
        SoakScenario.OutcomeLog.openAt(target);
        SoakScenario.OutcomeLog.record("lts-r-new-A-1,new,MEASURED,A,1700000000000,42,200,(none),yes,MISS,0,no,no,60,1700000000000,0,0," + java.util.UUID.randomUUID());
        SoakScenario.OutcomeLog.record("lts-r-rep-B-2,rep,MEASURED,B,1700000000001,7,200,(none),yes,HIT,0,no,no,60,1700000000001,1000000,1000000," + java.util.UUID.randomUUID());
        SoakScenario.OutcomeLog.close();

        List<String> lines = Files.readAllLines(target);
        assertThat(lines).hasSize(3);
        assertThat(lines.get(0)).isEqualTo(SoakScenario.OutcomeLog.HEADER);
        assertThat(SoakScenario.OutcomeLog.written()).isEqualTo(2);
        assertThat(SoakScenario.OutcomeLog.problem()).isNull();
    }

    @Test
    @DisplayName("every emitted row has as many fields as the header names")
    void rowsMatchTheHeaderArity(@TempDir Path dir) throws Exception {
        int expected = SoakScenario.OutcomeLog.HEADER.split(",", -1).length;
        Path target = dir.resolve("client-outcomes.csv");
        SoakScenario.OutcomeLog.openAt(target);
        SoakScenario.OutcomeLog.record("lts-r-new-A-1,new,WARMUP,A,1700000000000,42,-1,HttpTimeoutException,no,(absent),0,no,no,60,-1,-1,-1,");
        SoakScenario.OutcomeLog.close();

        assertThat(Files.readAllLines(target).get(1).split(",", -1)).hasSize(expected);
    }

    @Test
    @DisplayName("an abandoned request is retained with status -1 rather than dropped")
    void abandonedRequestsAreRetained(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("client-outcomes.csv");
        SoakScenario.OutcomeLog.openAt(target);
        SoakScenario.OutcomeLog.record("lts-r-new-A-9,new,MEASURED,A,1700000000000,30001,-1,HttpTimeoutException,no,(absent),0,no,no,60,-1,-1,-1");
        SoakScenario.OutcomeLog.close();

        assertThat(Files.readAllLines(target).get(1)).contains(",-1,").contains("HttpTimeoutException");
    }

    @Test
    @DisplayName("a writer failure is visible, is not fatal, and fails the verdict")
    void aWriterFailureIsVisibleAndNotFatal(@TempDir Path dir) throws Exception {
        // A regular file standing where a directory must be. The soak must not die for this, and must not
        // report a clean run either.
        Path blocker = dir.resolve("blocker");
        Files.writeString(blocker, "not a directory");

        assertThatCode(() -> SoakScenario.OutcomeLog.openAt(blocker.resolve("client-outcomes.csv")))
                .doesNotThrowAnyException();

        assertThat(SoakScenario.OutcomeLog.problem())
                .as("an unretained client side must gate the verdict, not pass quietly")
                .isNotNull()
                .contains("could not be opened");
    }

    @Test
    @DisplayName("records written before the log is opened are not silently counted as retained")
    void neverOpenedIsItsOwnProblem() {
        SoakScenario.OutcomeLog.record("lts-r-new-A-1,new,MEASURED,A,1,1,200,(none),yes,MISS,0,no,no,60,1700000000000,0,0");

        assertThat(SoakScenario.OutcomeLog.written()).isZero();
        assertThat(SoakScenario.OutcomeLog.problem()).isEqualTo("client outcomes were never opened");
    }

    @Test
    @DisplayName("the documented flush policy is a real number, not a comment")
    void theFlushPolicyIsBounded() {
        assertThat(SoakScenario.OutcomeLog.FLUSH_EVERY)
                .as("an unbounded buffer loses the whole run on an abnormal exit")
                .isPositive()
                .isLessThanOrEqualTo(10_000);
    }
}
