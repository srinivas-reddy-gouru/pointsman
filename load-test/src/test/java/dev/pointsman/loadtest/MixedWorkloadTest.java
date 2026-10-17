package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.pointsman.loadtest.MixedWorkload.Cohort.HIT;
import static dev.pointsman.loadtest.MixedWorkload.Cohort.LARGE;
import static dev.pointsman.loadtest.MixedWorkload.Cohort.SSE;
import static dev.pointsman.loadtest.MixedWorkload.Cohort.SSE_CANCEL;
import static dev.pointsman.loadtest.MixedWorkload.Cohort.SSE_SLOW;
import static dev.pointsman.loadtest.MixedWorkload.Cohort.SYNC;
import static dev.pointsman.loadtest.MixedWorkload.Cohort.SYNC_CANCEL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * THE MIXED WORKLOAD'S CHOICES, without a gateway. A cohort that is configured but not exercised is the failure this
 * harness exists to catch, so the classification is tested in both directions: behaviour that happened counts, and
 * behaviour that only looks similar (a "cancel" whose stream finished, a "hit" that missed) does not.
 */
class MixedWorkloadTest {

    static final String FULL_MIX = "sync=45,hit=15,sse=20,sse_slow=5,sse_cancel=5,sync_cancel=5,large=5";

    @Test
    @DisplayName("a mix must name known cohorts once each and sum to exactly 100")
    void mixesAreValidated() {
        assertThat(MixedWorkload.parse(FULL_MIX).share(SSE)).isEqualTo(20);
        assertThatThrownBy(() -> MixedWorkload.parse("sync=50,sse=40")).hasMessageContaining("sum to 90");
        assertThatThrownBy(() -> MixedWorkload.parse("sync=50,video=50")).hasMessageContaining("unknown cohort");
        assertThatThrownBy(() -> MixedWorkload.parse("sync=50,sync=50")).hasMessageContaining("named twice");
        assertThatThrownBy(() -> MixedWorkload.parse("sync")).hasMessageContaining("name=percent");
    }

    @Test
    @DisplayName("every hundred consecutive requests carry each cohort exactly its share, spread rather than bunched")
    void sharesAreExactAndInterleaved() {
        MixedWorkload.Mix mix = MixedWorkload.parse(FULL_MIX);
        for (long offset : new long[] {0, 1, 99, 1_234_567}) {
            Map<MixedWorkload.Cohort, Integer> seen = new EnumMap<>(MixedWorkload.Cohort.class);
            for (long n = offset; n < offset + 100; n++) seen.merge(MixedWorkload.pick(mix, n), 1, Integer::sum);
            for (MixedWorkload.Cohort c : MixedWorkload.Cohort.values()) {
                assertThat(seen.getOrDefault(c, 0)).as("%s in 100 from %d", c, offset).isEqualTo(mix.share(c));
            }
        }
        // A 5% cohort must not arrive as five consecutive requests: that would be one replica, one instant.
        int longestRun = 0;
        int run = 0;
        MixedWorkload.Cohort previous = null;
        for (long n = 0; n < 1000; n++) {
            MixedWorkload.Cohort c = MixedWorkload.pick(mix, n);
            run = c == previous ? run + 1 : 1;
            previous = c;
            if (c == SSE_CANCEL) longestRun = Math.max(longestRun, run);
        }
        assertThat(longestRun).isLessThanOrEqualTo(2);
    }

    /** The adaptive endurance packet's mix (17 Oct 2026): 20 points of sync and 10 of sse moved into the two groups. */
    static final String ADAPTIVE_MIX = "sync=25,grp_bal=10,grp_cost=10,hit=15,sse=10,sse_grp_bal=5,sse_grp_cost=5,"
            + "sse_slow=5,sse_cancel=5,sync_cancel=5,large=5";

    @Test
    @DisplayName("the adaptive mix keeps the reviewed total and delivery shape and only moves direct traffic into groups")
    void theAdaptiveMixKeepsTheReviewedShape() {
        MixedWorkload.Mix reviewed = MixedWorkload.parse(FULL_MIX);
        MixedWorkload.Mix adaptive = MixedWorkload.parse(ADAPTIVE_MIX);
        int streamingReviewed = 0;
        int streamingAdaptive = 0;
        for (MixedWorkload.Cohort c : MixedWorkload.Cohort.values()) {
            if (c.streaming()) {
                streamingReviewed += reviewed.share(c);
                streamingAdaptive += adaptive.share(c);
            }
        }
        assertThat(streamingAdaptive).as("streamed share unchanged").isEqualTo(streamingReviewed).isEqualTo(30);
        for (MixedWorkload.Cohort c : new MixedWorkload.Cohort[] {HIT, SSE_SLOW, SSE_CANCEL, SYNC_CANCEL, LARGE}) {
            assertThat(adaptive.share(c)).as("%s unchanged", c).isEqualTo(reviewed.share(c));
        }
        assertThat(adaptive.share(SYNC) + adaptive.share(MixedWorkload.Cohort.GRP_BAL)
                + adaptive.share(MixedWorkload.Cohort.GRP_COST)).isEqualTo(reviewed.share(SYNC));
        assertThat(adaptive.share(SSE) + adaptive.share(MixedWorkload.Cohort.SSE_GRP_BAL)
                + adaptive.share(MixedWorkload.Cohort.SSE_GRP_COST)).isEqualTo(reviewed.share(SSE));
        for (long offset : new long[] {0, 7, 1_234_567}) {
            Map<MixedWorkload.Cohort, Integer> seen = new EnumMap<>(MixedWorkload.Cohort.class);
            for (long n = offset; n < offset + 100; n++) seen.merge(MixedWorkload.pick(adaptive, n), 1, Integer::sum);
            for (MixedWorkload.Cohort c : MixedWorkload.Cohort.values()) {
                assertThat(seen.getOrDefault(c, 0)).as("%s in 100 from %d", c, offset).isEqualTo(adaptive.share(c));
            }
        }
        // the group cohorts are APPENDED, so a reviewed mix never draws one and keeps its slot assignment
        for (long n = 0; n < 1_000; n++) {
            assertThat(MixedWorkload.pick(reviewed, n).code).isIn("syn", "hit", "sse", "ssl", "ssc", "syc", "big");
        }
    }

    @Test
    @DisplayName("group cohorts request their group, every other cohort the one stub model")
    void groupCohortsRequestTheirGroups() throws Exception {
        assertThat(SoakScenario.JSON.readTree(MixedWorkload.body(MixedWorkload.Cohort.GRP_BAL, 1)).path("model").asText())
                .isEqualTo("load-bal");
        assertThat(SoakScenario.JSON.readTree(MixedWorkload.body(MixedWorkload.Cohort.SSE_GRP_COST, 1)).path("model").asText())
                .isEqualTo("load-cost");
        assertThat(SoakScenario.JSON.readTree(MixedWorkload.body(SYNC, 1)).path("model").asText()).isEqualTo("gpt-load");
        assertThat(MixedWorkload.Cohort.SSE_GRP_BAL.streaming()).isTrue();
        assertThat(MixedWorkload.Cohort.GRP_COST.streaming()).isFalse();
        assertThat(MixedWorkload.Cohort.GRP_BAL.balanced()).isTrue();
        assertThat(MixedWorkload.Cohort.GRP_COST.balanced()).isFalse();
        assertThat(MixedWorkload.exercised(MixedWorkload.Cohort.GRP_BAL, 200, "(absent)", MixedWorkload.StreamRead.NONE, false))
                .isTrue();
        assertThat(MixedWorkload.exercised(MixedWorkload.Cohort.GRP_COST, 503, "(absent)", MixedWorkload.StreamRead.NONE, false))
                .isFalse();
        assertThat(MixedWorkload.exercised(MixedWorkload.Cohort.SSE_GRP_COST, 200, "(absent)",
                new MixedWorkload.StreamRead(8, true, false), false)).isTrue();
        assertThat(MixedWorkload.exercised(MixedWorkload.Cohort.SSE_GRP_BAL, 200, "(absent)",
                new MixedWorkload.StreamRead(1, false, true), false)).as("a stream that did not finish").isFalse();
    }

    @Test
    @DisplayName("each cohort's minted id passes the correlation filter's character class")
    void cohortIdsSurviveTheFilter() {
        for (MixedWorkload.Cohort c : MixedWorkload.Cohort.values()) {
            assertThat(SoakScenario.clientRequestId(c.code, "B", 2_880_000L)).matches("[A-Za-z0-9._-]{1,128}");
            assertThat(MixedWorkload.Cohort.ofCode(c.code)).isEqualTo(c);
        }
    }

    @Test
    @DisplayName("streaming cohorts ask for a stream, the hit cohort reuses fifty prompts, the large cohort is large")
    void bodiesMatchTheirCohort() throws Exception {
        for (MixedWorkload.Cohort c : MixedWorkload.Cohort.values()) {
            JsonNode body = SoakScenario.JSON.readTree(MixedWorkload.body(c, 7));
            assertThat(body.path("stream").asBoolean(false)).as(c.name()).isEqualTo(c.streaming());
            assertThat(body.path("temperature").asDouble(-1)).as("temperature 0 keeps the semantic tier eligible")
                    .isEqualTo(0.0);
        }
        assertThat(MixedWorkload.prompt(HIT, 3)).isEqualTo(MixedWorkload.prompt(HIT, 53));
        assertThat(MixedWorkload.prompt(SYNC, 3)).isNotEqualTo(MixedWorkload.prompt(SYNC, 53));
        int large = MixedWorkload.prompt(LARGE, 1).length();
        assertThat(large).as("beyond the MiniLM window, far inside the 1 MiB body limit").isBetween(5_000, 100_000);
    }

    @Test
    @DisplayName("the SHIPPED stream stub reads to [DONE]; the cancel cohort leaves after the first content chunk")
    void theShippedStreamStubIsReadAsEachCohortIntends() throws Exception {
        String sse = shippedStreamBody();

        MixedWorkload.StreamRead full = MixedWorkload.readStream(stream(sse), SSE, 0);
        assertThat(full.done()).isTrue();
        assertThat(full.cancelled()).isFalse();
        assertThat(full.chunks()).isEqualTo(6);   // role, four content deltas, the usage-bearing finish chunk

        MixedWorkload.StreamRead slow = MixedWorkload.readStream(stream(sse), SSE_SLOW, 1);
        assertThat(slow).isEqualTo(full);

        AtomicBoolean closed = new AtomicBoolean();
        InputStream tracked = new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        };
        MixedWorkload.StreamRead cut = MixedWorkload.readStream(tracked, SSE_CANCEL, 0);
        assertThat(cut.cancelled()).isTrue();
        assertThat(cut.done()).isFalse();
        assertThat(cut.chunks()).isEqualTo(2);   // the role chunk carries no content; the first delta does
        assertThat(closed).as("closing the body is the client's disconnect").isTrue();
    }

    @Test
    @DisplayName("exercised means the behaviour happened - and look-alikes do not count")
    void exercisedIsObservedBehaviour() {
        MixedWorkload.StreamRead done = new MixedWorkload.StreamRead(6, true, false);
        MixedWorkload.StreamRead cut = new MixedWorkload.StreamRead(2, false, true);
        MixedWorkload.StreamRead none = MixedWorkload.StreamRead.NONE;

        assertThat(MixedWorkload.exercised(SYNC, 200, "MISS", none, false)).isTrue();
        assertThat(MixedWorkload.exercised(SYNC, 503, "(absent)", none, false)).isFalse();
        assertThat(MixedWorkload.exercised(HIT, 200, "HIT-L2", none, false)).isTrue();
        assertThat(MixedWorkload.exercised(HIT, 200, "MISS", none, false)).as("a miss is not a hit").isFalse();
        assertThat(MixedWorkload.exercised(SSE, 200, "(absent)", done, false)).isTrue();
        assertThat(MixedWorkload.exercised(SSE, 200, "(absent)", new MixedWorkload.StreamRead(3, false, false), false))
                .as("a stream that ended without [DONE]").isFalse();
        assertThat(MixedWorkload.exercised(SSE_CANCEL, 200, "(absent)", cut, false)).isTrue();
        assertThat(MixedWorkload.exercised(SSE_CANCEL, 200, "(absent)", done, false))
                .as("a cancel cohort whose stream completed never cancelled").isFalse();
        assertThat(MixedWorkload.exercised(SYNC_CANCEL, -1, "(absent)", none, true)).isTrue();
        assertThat(MixedWorkload.exercised(SYNC_CANCEL, 200, "MISS", none, false))
                .as("the provider answered before the abort").isFalse();
        assertThat(MixedWorkload.exercised(SYNC_CANCEL, -1, "(absent)", none, false))
                .as("a transport failure is not a client abort").isFalse();
    }

    @Test
    @DisplayName("the cohort gate names every configured cohort that was absent or under-exercised, and nothing else")
    void theCohortGateFailsForTheRightReasons() {
        MixedWorkload.Mix mix = MixedWorkload.parse("sync=50,hit=25,sync_cancel=25");
        Map<MixedWorkload.Cohort, long[]> counts = new EnumMap<>(MixedWorkload.Cohort.class);
        counts.put(SYNC, new long[] {1000, 1000});
        counts.put(HIT, new long[] {500, 460});          // 92% >= 90%
        counts.put(SYNC_CANCEL, new long[] {500, 480});  // 96% >= 95%
        assertThat(MixedWorkload.cohortFailure(mix, counts)).isNull();

        counts.put(HIT, new long[] {500, 440});          // 88%
        counts.remove(SYNC_CANCEL);
        String problem = MixedWorkload.cohortFailure(mix, counts);
        assertThat(problem).contains("hit exercised 440 of 500").contains("sync_cancel had no measured requests")
                .doesNotContain("sync exercised");
        assertThat(problem).as("an unconfigured cohort is not demanded").doesNotContain("sse");
    }

    private static String shippedStreamBody() throws IOException {
        Path stub = Path.of("wiremock", "mappings", "chat-completions-stream.json");
        return SoakScenario.JSON.readTree(Files.readString(stub)).path("response").path("body").asText();
    }

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
