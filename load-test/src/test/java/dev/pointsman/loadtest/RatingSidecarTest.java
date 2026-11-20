package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/** The adaptive packet's rating draws and record contract v2 (17-18 Oct 2026): sparse, deterministic, paced, every path
 *  exercised for certain, and every operation's fate recorded. */
class RatingSidecarTest {

    @Test
    @DisplayName("the second deployment is an openai_compatible row at the stub's /b; a null is never copied as text")
    void theSecondDeploymentCopiesNullsAsNulls() throws Exception {
        var openai = SoakScenario.JSON.readTree("{\"name\":\"openai\",\"adapter_type\":\"openai\",\"base_url\":null,"
                + "\"credential_ref\":null,\"credential_resolves\":true,\"quirks\":{},\"extra_headers\":{},\"timeout_ms\":null}");
        var b = SoakScenario.secondDeploymentBody(openai, "http://wiremock:8080/b");
        assertThat(b).containsEntry("name", "openai-b").containsEntry("adapter_type", "openai_compatible")
                .containsEntry("base_url", "http://wiremock:8080/b").containsEntry("enabled", true)
                .containsEntry("credential_ref", "env:OPENAI_API_KEY").doesNotContainKey("timeout_ms");
        assertThat(b.values()).as("no JSON null is ever copied as the text \"null\"").doesNotContain("null");
        assertThat(b.get("quirks")).isEqualTo(java.util.Map.of());
        var withTimeout = SoakScenario.JSON.readTree("{\"adapter_type\":\"openai\",\"quirks\":null,\"timeout_ms\":5000}");
        assertThat(SoakScenario.secondDeploymentBody(withTimeout, "b")).containsEntry("timeout_ms", 5000)
                .containsEntry("quirks", null);
    }

    @Test
    @DisplayName("0.5% of balanced answers are rated by default, by a pure function of the request number")
    void theRatedShareIsSparseAndDeterministic() {
        RatingSidecar s = new RatingSidecar(RatingSidecar.SOAK.config, (r, b) -> 202, System::currentTimeMillis);
        int rated = 0;
        int positive = 0;
        for (long n = 0; n < 1_000_000; n++) {
            assertThat(s.rated(n)).isEqualTo(s.rated(n));
            if (!s.rated(n)) continue;
            rated++;
            if (s.rating(n) == 1) positive++;
            assertThat(s.delaySeconds(n)).isBetween(1L, 300L);
        }
        assertThat(rated / 1_000_000.0).isBetween(0.0045, 0.0055);
        assertThat(positive / (double) rated).isBetween(0.45, 0.55);
    }

    @Test
    @DisplayName("follow-ups go by ordinal: exactly one in eight revised and one in eight withdrawn, so a short stage has both")
    void followUpsAreExactByOrdinal() {
        int revised = 0;
        int withdrawn = 0;
        for (long k = 0; k < 800; k++) {
            int f = RatingSidecar.followUpOf(k);
            if (f == 1) revised++;
            if (f == 2) withdrawn++;
        }
        assertThat(revised).isEqualTo(100);
        assertThat(withdrawn).isEqualTo(100);
        assertThat(RatingSidecar.followUpOf(3)).isEqualTo(1);
        assertThat(RatingSidecar.followUpOf(6)).isEqualTo(2);
    }

    @Test
    @DisplayName("posts are paced at least one spacing apart, in the order they come due, delayed and never dropped")
    void postsArePacedUnderTheFeedbackLimit() {
        var pacer = new RatingSidecar.Pacer(15_000);
        assertThat(pacer.reserve(1_000)).as("the first post goes now").isEqualTo(1_000);
        assertThat(pacer.reserve(2_000)).as("a burst waits for its slot").isEqualTo(16_000);
        assertThat(pacer.reserve(2_500)).isEqualTo(31_000);
        assertThat(pacer.reserve(100_000)).as("after a quiet spell, now again").isEqualTo(100_000);
        // a gateway bucket of 5 a minute refills one token every 12 s: posts 15 s apart never empty it, whatever the burst
        long last = Long.MIN_VALUE;
        double tokens = 5;
        var burst = new RatingSidecar.Pacer(RatingSidecar.SPACING_MS);
        for (int i = 0; i < 500; i++) {
            long slot = burst.reserve(200_000);
            if (last != Long.MIN_VALUE) {
                assertThat(slot - last).isGreaterThanOrEqualTo(RatingSidecar.SPACING_MS);
                tokens = Math.min(5, tokens + (slot - last) * 5 / 60_000.0);
            }
            assertThat(tokens).as("post %d finds a token", i).isGreaterThanOrEqualTo(1);
            tokens -= 1;
            last = slot;
        }
        assertThat(RatingSidecar.SPACING_MS).as("the default spacing is above the bucket's refill interval").isGreaterThan(12_000);
    }

    static List<JsonNode> records(Path dir) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        for (String line : Files.readAllLines(dir.resolve("rating-ops.jsonl"))) {
            if (!line.isBlank()) out.add(SoakScenario.JSON.readTree(line));
        }
        return out;
    }

    @Test
    @DisplayName("record contract v2: every operation ends in one record - sent with its status, a transport error, or a "
            + "missing receipt or decision id - with its identity, revision and times, and nothing is selected after the cutoff")
    void everyOperationIsRecordedWithItsFate(@TempDir Path dir) throws Exception {
        Map<String, Map<String, Object>> bodies = new ConcurrentHashMap<>();
        RatingSidecar.Config cfg = new RatingSidecar.Config(10_000, 20261017, 5, 150, 5_000, 20, 1);
        RatingSidecar s = new RatingSidecar(cfg, (receipt, body) -> {
            if ("boom".equals(receipt)) throw new java.io.IOException("connection reset");
            bodies.put(receipt + "|" + body.get("revision"), body);
            return ((Number) body.get("revision")).longValue() == 1 ? 500 : 202;   // every revision answered 500
        }, System::currentTimeMillis);
        long start = System.currentTimeMillis();
        s.start(dir, start, 400);
        s.maybeSchedule(0, null, "d0");          // ordinal 0: no receipt
        s.maybeSchedule(1, "r1", null);          // ordinal 1: no decision id
        for (int n = 2; n < 12; n++) {
            s.maybeSchedule(n, n == 5 ? "boom" : "r" + n, "d" + n);
        }
        while (System.currentTimeMillis() < start + 400 - 150 + 5) Thread.sleep(5);
        s.maybeSchedule(99, "r99", "d99");       // after the cutoff: not selected, no record
        s.finish(dir);

        List<JsonNode> recs = records(dir);
        assertThat(recs).allSatisfy(r -> assertThat(r.get("outcome").asText()).isIn("sent", "transport_error",
                "receipt_missing", "decision_id_missing"));
        assertThat(recs).noneMatch(r -> "d99".equals(r.get("decision_id").asText(null)));
        assertThat(recs).filteredOn(r -> "receipt_missing".equals(r.get("outcome").asText())).hasSize(1)
                .allSatisfy(r -> assertThat(r.get("op").asText()).isEqualTo("d0|0"));
        assertThat(recs).filteredOn(r -> "decision_id_missing".equals(r.get("outcome").asText())).hasSize(1);
        // ordinals 3 and 11 revise, 6 withdraws (n = ordinal here); n 5's rating and its follow-ups hit a transport error
        assertThat(recs).filteredOn(r -> "revision".equals(r.get("kind").asText())).extracting(r -> r.get("op").asText())
                .containsExactlyInAnyOrder("d3|1", "d11|1");
        assertThat(recs).filteredOn(r -> "revision".equals(r.get("kind").asText()))
                .allSatisfy(r -> assertThat(r.get("status").asInt()).isEqualTo(500));
        JsonNode withdrawal = recs.stream().filter(r -> "withdrawal".equals(r.get("kind").asText())).findFirst().orElseThrow();
        assertThat(withdrawal.get("op").asText()).isEqualTo("d6|2");
        assertThat(withdrawal.get("rating").isNull()).isTrue();
        assertThat(bodies.get("r6|2")).containsEntry("retract", true).doesNotContainKey("rating");
        assertThat(bodies.get("r3|1").get("rating")).isEqualTo(-((Integer) bodies.get("r3|0").get("rating")));
        assertThat(recs).filteredOn(r -> "transport_error".equals(r.get("outcome").asText()))
                .allSatisfy(r -> assertThat(r.get("error").asText()).isEqualTo("IOException"));
        for (JsonNode r : recs) {
            if (!"sent".equals(r.get("outcome").asText())) continue;
            assertThat(r.get("sent_at_ms").asLong()).isGreaterThanOrEqualTo(r.get("due_at_ms").asLong());
            assertThat(r.get("slot_at_ms").asLong()).isGreaterThanOrEqualTo(r.get("due_at_ms").asLong());
        }
        JsonNode summary = SoakScenario.JSON.readTree(Files.readString(dir.resolve("ratings.json")));
        assertThat(summary.get("record_contract").asText()).isEqualTo("rating-ops/v2");
        assertThat(summary.get("counts").get("not_selected_after_cutoff").asLong()).isEqualTo(1);
        assertThat(summary.get("select_until_ms").asLong()).isEqualTo(start + 400 - 150);
        // the producer's own output, kept for the checker's interface test (accept_adaptive_v2 controls read it)
        Path fixtures = Path.of("target", "contract-fixtures");
        Files.createDirectories(fixtures);
        Files.copy(dir.resolve("rating-ops.jsonl"), fixtures.resolve("rating-ops.jsonl"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(dir.resolve("ratings.json"), fixtures.resolve("ratings.json"), StandardCopyOption.REPLACE_EXISTING);
    }

    @Test
    @DisplayName("what is still waiting at the drain deadline is recorded as not sent, with its due time - never dropped")
    void whatTheDrainGivesUpIsRecorded(@TempDir Path dir) throws Exception {
        RatingSidecar.Config cfg = new RatingSidecar.Config(10_000, 20261017, 5, 0, 0, 20, 1_000);   // delays 1..300 s
        RatingSidecar s = new RatingSidecar(cfg, (r, b) -> 202, System::currentTimeMillis);
        long start = System.currentTimeMillis();
        s.start(dir, start, 1_000);
        s.maybeSchedule(7, "r7", "d7");
        s.finish(dir);   // drain 0: the deadline is the window's end, a second away; the rating is due 1..300 s out
        List<JsonNode> recs = records(dir);
        assertThat(recs).isNotEmpty().allSatisfy(r -> {
            assertThat(r.get("outcome").asText()).isEqualTo("not_sent_at_drain");
            assertThat(r.get("status").isNull()).isTrue();
            assertThat(r.get("due_at_ms").asLong()).isGreaterThan(start);
        });
    }
}
