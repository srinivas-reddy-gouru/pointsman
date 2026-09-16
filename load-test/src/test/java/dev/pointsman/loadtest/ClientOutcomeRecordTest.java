package dev.pointsman.loadtest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * THE CLIENT SIDE OF THE CORRELATION JOIN.
 *
 * <p>The +178 and the 252-row difference could not be resolved from the 16 September evidence for one blunt
 * reason: nothing on the client side was written per request. Outcomes existed only as aggregated counters, so
 * there was no key to join a ledger row against, and no record of which request observed which outcome.
 *
 * <p>Every test here drives the shipped methods. An earlier draft of this file re-implemented the writing inline
 * and asserted a regex against ids it had typed itself - it would have passed with {@code writeClientOutcomes}
 * deleted entirely, which is the same defect that voided the first heap test.
 */
class ClientOutcomeRecordTest {

    @BeforeEach
    void reset() {
        FaultScenario.clientOutcomes.clear();
    }

    @Test
    @DisplayName("the error code is read from a streamed refusal too, whose body arrives SSE-framed")
    void streamedRefusalsYieldTheirErrorCode() {
        // Mixed smoke of 16 September: a stream refused with 503 answered `data:{"error":{...}}`. Parsed as plain
        // JSON that is "(unparsed)", so a stream shed before admission would read as an unexplained missing
        // settlement instead of the documented refusal it was.
        String json = "{\"error\":{\"message\":\"Gateway is at capacity\",\"type\":\"overloaded_error\",\"code\":\"overloaded\"}}";
        assertThat(FaultScenario.errorCode(json)).isEqualTo("overloaded");
        assertThat(FaultScenario.errorCode("data:" + json + "\n\n")).isEqualTo("overloaded");
        assertThat(FaultScenario.errorCode("data: " + json + "\n\ndata: [DONE]\n\n")).isEqualTo("overloaded");
        assertThat(FaultScenario.errorCode("data: not json\n\n")).isEqualTo("(unparsed)");
        assertThat(FaultScenario.errorCode(null)).isEqualTo("(empty)");
    }

    @Test
    @DisplayName("the header names every column the reconciliation joins on")
    void headerCarriesTheJoinKeyAndOutcome() {
        assertThat(FaultScenario.CLIENT_OUTCOME_HEADER.split(",", -1))
                .as("client_request_id is the join key into usage_events; the rest is what the client observed")
                .containsExactly("client_request_id", "phase", "class", "replica", "started_at_ms",
                        "latency_ms", "http_status", "error_code", "id_echoed");
    }

    @Test
    @DisplayName("the minted id is one the correlation filter will accept and echo rather than replace")
    void themintedIdSurvivesTheCorrelationFilter() {
        // RequestCorrelationFilter accepts [A-Za-z0-9._-]{1,128} and SILENTLY REGENERATES anything else. An id
        // outside that class would be replaced by a random UUID: the echo would not match, and the key the
        // harness recorded would never appear in usage_events.client_request_id. This drives the real minting.
        for (long n : new long[] {0, 1, 2, 3, 2_880_001L, Integer.MAX_VALUE}) {
            for (FaultScenario.Class_ klass : FaultScenario.Class_.values()) {
                for (String replica : List.of("A", "B")) {
                    assertThat(FaultScenario.clientRequestId(klass, replica, n))
                            .matches("[A-Za-z0-9._-]{1,128}");
                }
            }
        }
    }

    @Test
    @DisplayName("the minted id is unique per request and carries class and replica")
    void themintedIdDistinguishesEveryRequest() {
        // Two requests sharing an id would silently collapse into one row of the join, understating attempts.
        List<String> ids = List.of(
                FaultScenario.clientRequestId(FaultScenario.Class_.CAPPED, "A", 1),
                FaultScenario.clientRequestId(FaultScenario.Class_.CAPPED, "B", 1),
                FaultScenario.clientRequestId(FaultScenario.Class_.UNCAPPED, "A", 1),
                FaultScenario.clientRequestId(FaultScenario.Class_.CAPPED, "A", 2));
        assertThat(ids).doesNotHaveDuplicates();
        assertThat(ids.get(0)).contains("A").isNotEqualTo(ids.get(2));
    }

    @Test
    @DisplayName("every recorded row has exactly as many fields as the header names")
    void rowsMatchTheHeaderArity() {
        // Synthetic rows: fire() needs a live socket, so the row LITERAL cannot be driven here. What this pins is
        // that the header and the emitted shape agree in arity - a shifted column misjoins every row after it.
        int expected = FaultScenario.CLIENT_OUTCOME_HEADER.split(",", -1).length;
        FaultScenario.clientOutcomes.add("ltc-cap-A-1,FAULT,CAPPED,A,1700000000000,42,200,(none),yes");
        FaultScenario.clientOutcomes.add(
                "ltc-unc-B-2,RECOVERY_SETTLED,UNCAPPED,B,1700000000001,30000,-1,HttpTimeoutException,no");
        for (String row : FaultScenario.clientOutcomes) {
            assertThat(row.split(",", -1)).as("row: %s", row).hasSize(expected);
        }
    }

    @Test
    @DisplayName("the shipped writer emits a header and one line per request")
    void theWriterEmitsEveryOutcome(@TempDir Path dir) throws Exception {
        FaultScenario.clientOutcomes.add("ltc-cap-A-1,FAULT,CAPPED,A,1700000000000,42,200,(none),yes");
        FaultScenario.clientOutcomes.add("ltc-unc-B-2,FAULT,UNCAPPED,B,1700000000001,55,200,(none),yes");

        Path target = dir.resolve("nested").resolve("client-outcomes.csv");
        FaultScenario.writeClientOutcomes(target);

        List<String> written = Files.readAllLines(target);
        assertThat(written).hasSize(3);
        assertThat(written.get(0)).isEqualTo(FaultScenario.CLIENT_OUTCOME_HEADER);
        assertThat(written.get(1)).startsWith("ltc-cap-A-1,");
        assertThat(written.get(2)).startsWith("ltc-unc-B-2,");
    }

    @Test
    @DisplayName("an abandoned request is written, not dropped")
    void abandonedRequestsAreRetained(@TempDir Path dir) throws Exception {
        // The client giving up is a real outcome with real accounting consequences: the provider attempt may
        // still have been made and charged (UNKNOWN, or an unsettled stream keeping its prompt estimate). A row
        // that is simply absent cannot say that, and its cost would look like an unexplained ledger entry.
        FaultScenario.clientOutcomes.add("ltc-cap-A-7,FAULT,CAPPED,A,1700000000000,30001,-1,HttpTimeoutException,no");
        Path target = dir.resolve("client-outcomes.csv");
        FaultScenario.writeClientOutcomes(target);
        assertThat(Files.readAllLines(target).get(1)).contains(",-1,").contains("HttpTimeoutException");
    }

    @Test
    @DisplayName("a retention failure is reported, never thrown away and never fatal")
    void aRetentionFailureIsVisibleAndNotFatal(@TempDir Path dir) throws Exception {
        // A regular file standing where a directory must be: createDirectories fails. The writer must neither
        // abort the run's reporting nor pretend it succeeded - report() calls it before any gate can return.
        Path blocker = dir.resolve("blocker");
        Files.writeString(blocker, "not a directory");
        FaultScenario.clientOutcomes.add("ltc-cap-A-1,FAULT,CAPPED,A,1700000000000,42,200,(none),yes");

        Path impossible = blocker.resolve("client-outcomes.csv");
        assertThatCode(() -> FaultScenario.writeClientOutcomes(impossible)).doesNotThrowAnyException();
        assertThat(Files.exists(impossible)).isFalse();
    }
}
