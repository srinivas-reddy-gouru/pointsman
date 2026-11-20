package dev.pointsman.gateway.routing.bandit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.observability.GatewayTracing;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.RoutingOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ts2 composition parity (accountable-learning contract, section 3): the learner recomposes a decision's reward from the
 * immutable context the gateway sent - on arrival, to check the base, and later, to fold in a rating. Two implementations
 * of one formula drift unless something holds them together, so this test drives the REAL {@link RewardReporter} over a
 * grid (both compositions, preferences, latencies, usage shapes, candidate sets, price classes, a judge score), records
 * every wire request it sends, and records what the REAL {@link RewardComputer} composes for the same signals with a
 * rating of 0, 0.5 and 1 present at request time. {@code policy-service/tests/test_ts2_context_parity.py} validates each
 * request through the learner's own schema and requires {@code ts2.compose} to reproduce the base and every rated value
 * within 1e-9: a late rating must land exactly where the same rating at request time would have.
 *
 * <p>Regenerate deliberately: {@code ./mvnw test -Dtest=Ts2ContextParityTest -Dpointsman.fixture.write=true}.
 */
class Ts2ContextParityTest {

    private static final Path FIXTURE = Path.of("src/test/resources/bandit/ts2_context_parity.json");
    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-00000000c0de");

    private record Usage3(int prompt, int completion, String finish) { }

    private static RegistrySnapshot.ModelEntry model(String id, String in, String out) {
        return new RegistrySnapshot.ModelEntry("v", id, in == null ? null : new BigDecimal(in),
                out == null ? null : new BigDecimal(out), 128_000, null, Map.of(), null, null, List.of(), null, null,
                null, null, null, null, null, null, null);
    }

    private static final RegistrySnapshot PRICES;

    static {
        Map<String, RegistrySnapshot.ModelEntry> m = new HashMap<>();
        for (var e : List.of(model("declared", "0.001", "0.002"), model("free", "0", "0"),
                model("unknown", null, null), model("cheap", "0.0001", "0.0002"), model("dear", "0.01", "0.03"))) {
            m.put(e.modelId(), e);
        }
        PRICES = new RegistrySnapshot(7, m, Map.of(), Map.of(), Map.of());
    }

    /** One grid point: the reporter's request plus the computer's rated values for the same signals. */
    private static ObjectNode runCase(ObjectMapper json, RewardComposition composition, double preference,
                                      long latency, Usage3 u, List<String> candidates, String served,
                                      Double judge) throws Exception {
        RewardProperties props = new RewardProperties(2000L, 0.8, null,
                new RewardProperties.Judge(judge != null, judge != null ? 1.0 : 0.0),
                Map.of("t", new RewardProperties.TenantOverride(1.5, Map.of("latency", 0.7, "explicit", 2.0))),
                preference, null);
        RewardComputer computer = new RewardComputer(props, composition);
        PolicyClient client = mock(PolicyClient.class);
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenReturn(PRICES);
        JudgeScorer scorer = (m, t) -> Optional.ofNullable(judge);
        RewardReporter reporter = new RewardReporter(client, computer, registry, null, props,
                judge == null ? Optional.empty() : Optional.of(scorer), GatewayTracing.disabled(),
                new SimpleMeterRegistry(), 10, 1, 1, 1000, 15, 1000);
        try {
            RoutingOutcome outcome = new RoutingOutcome("d", 1_700_000_000_000L, "v:" + served, "bandit",
                    SamplingKey.compose("t", "chat", composition), "posterior", candidates);
            reporter.reportAsync(outcome, latency, served, new Usage(u.prompt(), u.completion(),
                    u.prompt() + u.completion()), u.finish(), OWNER, PRICES);
            reporter.awaitIdle(Duration.ofSeconds(5));
        } finally {
            reporter.stop();
        }
        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(client).rewardOrThrow(sent.capture());
        PolicyRewardRequest request = sent.getValue();

        // the same signals the reporter composed, rebuilt here from the grid inputs and the same admitted prices
        boolean priced = PRICES.isPriced(served);
        Double cost = priced ? PRICES.cost(served, u.prompt(), u.completion()).doubleValue() : null;
        List<Double> candidateCosts = null;
        if (cost != null && candidates.size() >= 2) {
            candidateCosts = new ArrayList<>();
            for (String arm : candidates) {
                String m = arm.substring(arm.indexOf(':') + 1);
                if (PRICES.isPriced(m)) {
                    candidateCosts.add(PRICES.cost(m, u.prompt(), u.completion()).doubleValue());
                }
            }
        }
        ObjectNode c = json.createObjectNode();
        c.set("request", json.valueToTree(request));   // trimmed to its context below, except for the samples
        ObjectNode rated = c.putObject("rated");
        for (Double q : new Double[] {null, 0.0, 0.5, 1.0}) {
            RewardComputer.RewardBreakdown b = computer.compute(new RewardComputer.RewardSignals(false, latency,
                    u.finish(), u.prompt(), u.completion(), cost == null ? 0.0 : cost, candidateCosts, q, judge),
                    "t", "chat");
            if (q == null) {
                // the rebuilt signals ARE the reporter's: its base is this composition, or absent with reward 0
                assertThat(request.reward()).as("rebuilt base for %s", c)
                        .isEqualTo(b.present() ? b.reward() : 0.0);
                c.put("base_present", b.present());
            } else if (b.present()) {
                rated.put(String.valueOf(q), b.reward());
            } else {
                rated.putNull(String.valueOf(q));
            }
        }
        return c;
    }

    @Test
    void theLearnersRecompositionAndTheJavaComputerAgreeOnEveryContextTheReporterSends() throws Exception {
        ObjectMapper json = new ObjectMapper();
        ObjectNode doc = json.createObjectNode();
        doc.put("schema", "ts2-context-parity/v1");
        doc.put("note", "Generated by Ts2ContextParityTest from the real RewardReporter and RewardComputer "
                + "(tenant override latency 0.7, explicit 2.0, cost weight 1.5; global cost weight 0.8). "
                + "Do not edit by hand.");
        ArrayNode cases = doc.putArray("cases");
        ArrayNode requests = doc.putArray("requests");   // full wire requests: one per composition x price class
        List<Usage3> usages = List.of(new Usage3(300, 200, "stop"), new Usage3(10, 0, "stop"),
                new Usage3(300, 200, "length"));
        List<List<String>> candidateSets = List.of(List.of(), List.of("v:unknown"), List.of("v:cheap", "v:dear"));
        java.util.Set<String> sampled = new java.util.HashSet<>();
        for (RewardComposition composition : RewardComposition.values()) {
            for (double p : new double[] {0.0, 0.3, 1.0}) {
                for (long latency : new long[] {100, 9000}) {
                    for (Usage3 u : usages) {
                        for (List<String> others : candidateSets) {
                            for (String served : List.of("declared", "free", "unknown")) {
                                for (Double judge : new Double[] {null, 0.4}) {
                                    List<String> candidates = new ArrayList<>();
                                    if (!others.isEmpty()) {
                                        candidates.add("v:" + served);
                                        candidates.addAll(others);
                                    }
                                    ObjectNode c = runCase(json, composition, p, latency, u, candidates, served,
                                            judge);
                                    JsonNode request = c.remove("request");
                                    String sample = composition + "/" + served;
                                    if (!sampled.contains(sample)) {
                                        sampled.add(sample);
                                        requests.add(request);
                                    }
                                    c.set("context", request.get("reward_context"));
                                    c.set("reward", request.get("reward"));
                                    cases.add(c);
                                }
                            }
                        }
                    }
                }
            }
        }
        if (Boolean.getBoolean("pointsman.fixture.write")) {
            Files.createDirectories(FIXTURE.getParent());
            Files.writeString(FIXTURE, json.writeValueAsString(doc) + "\n");
        }
        assertThat(FIXTURE).as("fixture missing: regenerate with -Dpointsman.fixture.write=true").exists();
        JsonNode committed = json.readTree(FIXTURE.toFile());
        JsonNode generated = json.readTree(json.writeValueAsString(doc));   // the same parse path as the file
        for (String part : new String[] {"cases", "requests"}) {
            assertThat(committed.get(part).size()).isEqualTo(generated.get(part).size());
            for (int i = 0; i < generated.get(part).size(); i++) {
                assertThat(committed.get(part).get(i)).as("%s %d: the reporter's wire or the computer changed", part, i)
                        .isEqualTo(generated.get(part).get(i));
            }
        }
    }
}
