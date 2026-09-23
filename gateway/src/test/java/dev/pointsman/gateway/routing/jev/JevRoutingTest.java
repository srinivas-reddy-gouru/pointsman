package dev.pointsman.gateway.routing.jev;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.strategy.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class JevRoutingTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<ChatMessage> MESSAGES = List.of(new ChatMessage("user", "Write a Java sort."));
    static final List<RouteCandidate> CANDIDATES = List.of(RouteCandidate.of("a", "general"), RouteCandidate.of("b", "coder"));

    static JevProperties properties(String... overrides) {
        Map<String, Object> values = new HashMap<>();
        String prefix = "pointsman.jev.";
        values.put(prefix + "enabled", "true");
        values.put(prefix + "api-key", "test-secret");
        values.put(prefix + "allowed-tenants[0]", "tenant-a");
        values.put(prefix + "task-models.code[0]", "not-eligible");
        values.put(prefix + "task-models.code[1]", "coder");
        for (int i = 0; i < overrides.length; i += 2) values.put(prefix + overrides[i], overrides[i+1]);
        return new Binder(new MapConfigurationPropertySource(values))
                .bind("pointsman.jev", Bindable.of(JevProperties.class)).get();
    }

    static ObjectNode response(String task, double confidence) {
        ObjectNode root = JSON.createObjectNode();root.put("model", "jev-1.13.0");
        root.putObject("usage").put("input_tokens", 25).put("output_tokens", 1);
        ObjectNode answer = root.putObject("answers").putObject("task");
        answer.put("type", "choice").put("choice", task).put("confidence", confidence);
        ObjectNode probabilities = answer.putObject("probabilities");
        JevAssessment.TASKS.forEach(key -> probabilities.put(key, key.equals(task) ? 1.0 : 0.0));
        return root;
    }

    static JevTransport.Reply reply(ObjectNode root) throws Exception {
        return new JevTransport.Reply(200, JSON.writeValueAsBytes(root));
    }

    static JevClassifier classifier(JevTransport transport) {
        return new JevClassifier(properties(), transport, JSON, new SimpleMeterRegistry());
    }

    @Test void sendsCompleteAcceptedConversationAndVersionedQuestion() throws Exception {
        AtomicReference<byte[]> sent = new AtomicReference<>();
        var classifier = classifier(bytes -> { sent.set(bytes);return reply(response("code", .9)); });
        var messages = List.of(new ChatMessage("system", "Be helpful"), new ChatMessage("user", "Use that earlier code"));
        assertThat(classifier.classify(messages).task()).isEqualTo("code");
        var payload = JSON.readTree(sent.get());
        assertThat(payload.path("state").path("messages").size()).isEqualTo(2);
        assertThat(payload.path("state").path("messages").get(1).path("content").asText()).isEqualTo("Use that earlier code");
        assertThat(payload.path("questions").path("task").path("criteria").size()).isEqualTo(7);
        assertThat(new String(sent.get(), java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("test-secret", "tenant-a");
    }

    @Test void oversizedContextNeverCallsRemoteAndIsNotTruncated() {
        AtomicInteger calls = new AtomicInteger();
        var c = new JevClassifier(properties("max-input-characters", "4"), b -> { calls.incrementAndGet();return reply(response("code", 1)); }, JSON, new SimpleMeterRegistry());
        assertThat(c.classify(MESSAGES).reason()).isEqualTo("input_limit");assertThat(calls).hasValue(0);
    }

    @Test void utf8PayloadLimitIsSeparateFromCharacterLimit() {
        var c = new JevClassifier(properties("max-request-bytes", "1"), b -> { throw new AssertionError("network"); }, JSON, new SimpleMeterRegistry());
        assertThat(c.classify(MESSAGES).reason()).isEqualTo("input_limit");
    }

    @Test void unsupportedToolContextNeverCallsRemote() {
        var c = classifier(b -> { throw new AssertionError("network"); });
        assertThat(c.classify(List.of(new ChatMessage("tool", "result"))).reason()).isEqualTo("unsupported_context");
        assertThat(c.classify(List.of(new ChatMessage(null, "result"))).reason()).isEqualTo("unsupported_context");
    }

    @Test void lowConfidenceAndUnknownAbstain() {
        assertThat(classifier(b -> reply(response("code", .2))).classify(MESSAGES).reason()).isEqualTo("low_confidence");
        assertThat(classifier(b -> reply(response("unknown", 1))).classify(MESSAGES).reason()).isEqualTo("unknown_task");
    }

    @Test void malformedDistributionVersionAndChoiceAreRefused() {
        var version = response("code", 1);version.put("model", "jev-latest");
        var distribution = response("code", 1);((ObjectNode)distribution.at("/answers/task/probabilities")).put("chat", 1);
        var choice = response("code", 1);((ObjectNode)choice.at("/answers/task")).put("choice", "invented");
        for (var invalid : List.of(version, distribution, choice)) {
            assertThat(classifier(b -> reply(invalid)).classify(MESSAGES).reason()).isEqualTo("invalid_or_failed_response");
        }
    }

    @Test void missingUsageDoesNotBecomeZeroCost() {
        var meters = new SimpleMeterRegistry();var root = response("code", 1);root.remove("usage");
        var c = new JevClassifier(properties(), b -> reply(root), JSON, meters);
        assertThat(c.classify(MESSAGES).reason()).isEqualTo("invalid_usage");
        assertThat(meters.get("pointsman.jev.usage.unverified").counter().count()).isEqualTo(1);
        assertThat(meters.find("pointsman.jev.input.tokens").counter()).isNull();
    }

    @Test void duplicateJsonKeysAreRefused() throws Exception {
        String data = JSON.writeValueAsString(response("code", 1)).replace("\"model\":", "\"model\":\"jev-1.13.0\",\"model\":");
        assertThat(classifier(b -> new JevTransport.Reply(200, data.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .classify(MESSAGES).reason()).isEqualTo("invalid_or_failed_response");
    }

    @Test void timeoutRefusesAndReleasesCapacity() {
        AtomicInteger calls = new AtomicInteger();
        var c = classifier(b -> { if (calls.getAndIncrement() == 0) throw new TimeoutException();return reply(response("code", 1)); });
        assertThat(c.classify(MESSAGES).reason()).isEqualTo("timeout");
        assertThat(c.classify(MESSAGES).task()).isEqualTo("code");
    }

    @Test void interruptionSurvivesFallback() {
        try {
            assertThat(classifier(b -> { throw new InterruptedException(); }).classify(MESSAGES).reason()).isEqualTo("interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally { Thread.interrupted(); }
    }

    @Test void classificationCannotResurrectAnExcludedModel() {
        var strategy = new JevStrategy(properties(), classifier(b -> reply(response("code", 1))), new SimpleMeterRegistry());
        var result = strategy.select(RoutingContext.of("group", "tenant-a", MESSAGES), CANDIDATES);
        assertThat(result.candidate()).isSameAs(CANDIDATES.get(1));
        assertThat(result.samplingKey()).isNull();assertThat(result.context()).isNull();
        var excluded = List.of(CANDIDATES.getFirst(), RouteCandidate.of("c", "other"));
        assertThat(strategy.select(RoutingContext.of("group", "tenant-a", MESSAGES), excluded).candidate()).isSameAs(excluded.getFirst());
    }

    @Test void unapprovedTenantDisabledFeatureAndSingleModelMakeNoCall() {
        var c = classifier(b -> { throw new AssertionError("network"); });
        var strategy = new JevStrategy(properties(), c, new SimpleMeterRegistry());
        assertThat(strategy.select(RoutingContext.of("group", "other", MESSAGES), CANDIDATES).candidate()).isSameAs(CANDIDATES.getFirst());
        assertThat(strategy.select(RoutingContext.of("group", "tenant-a", MESSAGES), List.of(CANDIDATES.getFirst())).candidate()).isSameAs(CANDIDATES.getFirst());
        var off = new JevStrategy(properties("enabled", "false"), c, new SimpleMeterRegistry());
        assertThat(off.select(RoutingContext.of("group", "tenant-a", MESSAGES), CANDIDATES).provenance()).contains("disabled");
    }

    @Test void validatedHintAvoidsRemoteCall() {
        var strategy = new JevStrategy(properties(), classifier(b -> { throw new AssertionError("network"); }), new SimpleMeterRegistry());
        assertThat(strategy.select(RoutingContext.of("group", "tenant-a", MESSAGES, "code"), CANDIDATES).candidate()).isSameAs(CANDIDATES.get(1));
    }

    @Test void successAndAbstentionAreReusedAcrossTiersButNotRequests() {
        for (boolean success : List.of(true, false)) {
            AtomicInteger calls = new AtomicInteger();
            var strategy = new JevStrategy(properties(), classifier(b -> { calls.incrementAndGet();return reply(response("code", success ? 1 : .2)); }), new SimpleMeterRegistry());
            var capture = new RoutingOutcome.Capture();
            for (String tier : List.of("cheap", "premium")) {
                strategy.select(RoutingContext.of("logical", "tenant-a", MESSAGES, null, tier, capture.jevMemo()), CANDIDATES);
            }
            assertThat(calls).hasValue(1);
            strategy.select(RoutingContext.of("logical", "tenant-a", MESSAGES, null, "cheap", new RoutingOutcome.Capture().jevMemo()), CANDIDATES);
            assertThat(calls).hasValue(2);
        }
    }

    @Test void assessmentFailureIsMemoizedRatherThanRetriedInAnotherTier() {
        var memo = new JevAssessment.Memo();var calls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            assertThat(memo.once(() -> { calls.incrementAndGet();throw new IllegalStateException(); }).reason())
                    .isEqualTo("assessment_failed");
        }
        assertThat(calls).hasValue(1);
    }

    @Test void invalidConfigurationFailsAndCredentialsAreRedacted() {
        assertThat(properties().toString()).doesNotContain("test-secret");
        for (String[] invalid : List.of(new String[]{"endpoint", "http://example.com"}, new String[]{"model", "jev-latest"},
                new String[]{"allowed-tenants[0]", "*"}, new String[]{"timeout-ms", "0"}, new String[]{"minimum-confidence", "NaN"})) {
            assertThatThrownBy(() -> properties(invalid)).isInstanceOf(RuntimeException.class);
        }
    }

    @Test void upstreamErrorCountsUnknownUsageAndReturnsPriorityFallback() {
        var meters = new SimpleMeterRegistry();
        var c = new JevClassifier(properties(), b -> new JevTransport.Reply(429, new byte[0]), JSON, meters);
        var strategy = new JevStrategy(properties(), c, meters);
        var result = strategy.select(RoutingContext.of("group", "tenant-a", MESSAGES), CANDIDATES);
        assertThat(result.candidate()).isSameAs(CANDIDATES.getFirst());
        assertThat(result.provenance()).contains("upstream_rate_limit");
        assertThat(meters.get("pointsman.jev.usage.unverified").counter().count()).isEqualTo(1);
    }
}
