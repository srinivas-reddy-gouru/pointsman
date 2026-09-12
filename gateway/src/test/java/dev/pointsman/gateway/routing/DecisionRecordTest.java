package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.routing.bandit.BanditParameters;
import dev.pointsman.gateway.routing.bandit.BanditStrategy;
import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.routing.strategy.DecisionContext;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * F08 (September 2026 review): the decision log could not reconstruct the deployed policy. A
 * Thompson row stored arm ids and Beta parameters but not the deprecation multiplier each draw
 * was weighted with, and a LinTS row stored its sampling key but not the feature vector it
 * sampled with. The context column now carries a versioned decision record; these pin that
 * every newly logged field round-trips, and that the propensity column is honest on a
 * cold-start row with a penalty active (1/n is NOT the probability of a weighted argmax).
 */
class DecisionRecordTest {

    private final DecisionLogRepository repository = mock(DecisionLogRepository.class);
    private final ObjectMapper json = new ObjectMapper();
    private final List<DecisionLogEntry> rows = new CopyOnWriteArrayList<>();
    private DecisionLogger logger;

    private static final RouteCandidate A = new RouteCandidate("openai:gpt-4o-mini", "openai", "gpt-4o-mini", 1);
    private static final RouteCandidate B = new RouteCandidate("anthropic:claude-haiku-4-5", "anthropic",
            "claude-haiku-4-5", 1, true);   // deprecated
    private static final List<RouteCandidate> CANDIDATES = List.of(A, B);

    private DecisionLogger logger() {
        doAnswer(inv -> { rows.add(inv.getArgument(0)); return inv.getArgument(0); })
                .when(repository).save(any());
        logger = new DecisionLogger(repository, json, new SimpleMeterRegistry(), 1.0, 8, 1_000);
        return logger;
    }

    @AfterEach
    void shutDown() {
        if (logger != null) {
            logger.stop();
        }
    }

    private static Map<String, Double> weights(double forB) {
        Map<String, Double> w = new LinkedHashMap<>();
        w.put(A.id(), 1.0);
        w.put(B.id(), forB);
        return w;
    }

    private JsonNode onlyRow() throws Exception {
        logger.awaitIdle(java.time.Duration.ofSeconds(5));
        assertThat(rows).hasSize(1);
        return json.readTree(rows.get(0).context());
    }

    @Test
    @DisplayName("a Thompson row round-trips the deployed policy: ordered candidates, multipliers, floor, sampler, snapshot id, features")
    void aThompsonRecordRoundTripsEveryField() throws Exception {
        logger();
        BanditParameters params = new BanditParameters(9, Map.of("t:chat",
                Map.of(A.id(), new Beta(3, 1), B.id(), new Beta(1, 3))), System.currentTimeMillis());
        DecisionContext ctx = DecisionContext.of("chat", 100);
        logger.logBandit("d-1", "t:chat", CANDIDATES, A, BanditStrategy.PROVENANCE_POSTERIOR, params,
                weights(0.5), 0.05, ctx);

        JsonNode record = onlyRow();
        assertThat(record.get("v").asInt()).isEqualTo(DecisionLogger.DECISION_RECORD_VERSION);
        assertThat(record.get("sampling_key").asText()).isEqualTo("t:chat");
        assertThat(record.get("candidates")).extracting(JsonNode::asText).containsExactly(A.id(), B.id());
        assertThat(record.get("selection_weights").get(A.id()).asDouble()).isEqualTo(1.0);
        assertThat(record.get("selection_weights").get(B.id()).asDouble())
                .as("the deprecation multiplier the draw was weighted with").isEqualTo(0.5);
        assertThat(record.get("exploration_floor").asDouble()).isEqualTo(0.05);
        assertThat(record.get("sampler").asText()).isEqualTo(DecisionLogger.SAMPLER_THOMPSON);
        assertThat(record.get("params_version").asLong()).isEqualTo(9L);
        JsonNode features = record.get("features");
        assertThat(features.get("schema").asText()).isEqualTo(DecisionContext.SCHEMA);
        assertThat(features.get("task_type").asText()).isEqualTo("chat");
        assertThat(features.get("log_prompt_length").asDouble()).isEqualTo(Math.log(100));
        double[] x = json.treeToValue(features.get("x"), double[].class);
        assertThat(x).as("the exact vector").containsExactly(ctx.x());
        assertThat(rows.get(0).propensity()).as("posterior draw: reconstructed offline").isNull();
        assertThat(rows.get(0).posteriors()).contains("3");
    }

    @Test
    @DisplayName("a cold-start row with a penalty active logs NULL, not the 1/n it is not")
    void aColdStartRowWithAPenaltyIsNotOneOverN() throws Exception {
        logger();
        logger.logBandit("d-2", "t:chat", CANDIDATES, B, BanditStrategy.PROVENANCE_UNIFORM_PRIOR, null,
                weights(0.5), null, DecisionContext.of("chat", 10));
        onlyRow();
        assertThat(rows.get(0).propensity())
                .as("two Beta(1,1) draws with one halved select the halved arm with p~0.25, not 0.5")
                .isNull();
        assertThat(rows.get(0).posteriors()).as("the implied priors are logged for the reconstruction")
                .contains("\"alpha\":1");
    }

    @Test
    @DisplayName("a cold-start row with unit multipliers, and a floor pick, stay exactly 1/n")
    void uniformRowsStayOneOverN() throws Exception {
        logger();
        logger.logBandit("d-3", "t:chat", CANDIDATES, A, BanditStrategy.PROVENANCE_UNIFORM_PRIOR, null,
                weights(1.0), null, null);
        logger.logBandit("d-4", "t:chat", CANDIDATES, B, BanditStrategy.PROVENANCE_EXPLORATION_FLOOR, null,
                weights(0.5), 0.1, null);
        logger.awaitIdle(java.time.Duration.ofSeconds(5));
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).propensity()).isEqualTo(0.5);
        assertThat(rows.get(1).propensity()).as("the floor pick ignored the posteriors AND the weights").isEqualTo(0.5);
        assertThat(json.readTree(rows.get(0).context()).get("features").isNull())
                .as("a record without a context says so").isTrue();
    }

    @Test
    @DisplayName("a LinTS row carries the feature vector it sampled with and its multipliers")
    void aLintsRecordCarriesTheVector() throws Exception {
        logger();
        DecisionContext ctx = DecisionContext.of("code", 2048);
        logger.logLints("d-5", "t:code", CANDIDATES, A, BanditStrategy.PROVENANCE_POSTERIOR,
                Map.of("sampler", "lints", "v", 0.5), 4L, weights(0.5), ctx);
        JsonNode record = onlyRow();
        assertThat(record.get("sampler").asText()).isEqualTo(DecisionLogger.SAMPLER_LINTS);
        assertThat(json.treeToValue(record.get("features").get("x"), double[].class)).containsExactly(ctx.x());
        assertThat(record.get("selection_weights").get(B.id()).asDouble()).isEqualTo(0.5);
        assertThat(record.get("exploration_floor").isNull()).isTrue();
        assertThat(rows.get(0).posteriors()).contains("\"sampler\":\"lints\"");
    }
}
