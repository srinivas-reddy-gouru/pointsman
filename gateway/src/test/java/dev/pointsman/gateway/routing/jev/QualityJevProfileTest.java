package dev.pointsman.gateway.routing.jev;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.quality.policy.QualityPolicyDocument;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersion;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository;
import dev.pointsman.gateway.quality.policy.RegistryDigests;
import dev.pointsman.gateway.quality.routing.QualityGuardedStrategy;
import dev.pointsman.gateway.quality.routing.QualityLabelCounts;
import dev.pointsman.gateway.quality.routing.QualityRouteConstraint;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Jev as a TASK SOURCE for quality profiles (S6, AQ45, AQ16): the label picks a profile, never eligibility. A confident
 * misclassification lands in the wrong profile's own qualified set and nowhere else; abstention, a disabled
 * classifier, a tenant not opted in and a classifier version the evidence was not gathered with all fall to the group
 * default, each with its closed reason; one remote call per request across constraint and selection.
 */
class QualityJevProfileTest {

    static final Instant NOW = Instant.now();
    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "extractor", rate("0.0001"), "coder", rate("0.0004"), "base", rate("0.003"))));
    final QualityPolicySnapshot snapshot = new QualityPolicySnapshot(Mockito.mock(QualityPolicyVersionRepository.class),
            QualityProperties.defaults(), null);
    final QualityGuardedStrategy strategy = new QualityGuardedStrategy(snapshot, registry, QualityLabelCounts.NONE,
            new SimpleMeterRegistry(), Instant::now, () -> RandomGenerator.of("L64X128MixRandom"));
    final AtomicInteger calls = new AtomicInteger();
    final AtomicReference<String> answer = new AtomicReference<>("extract");
    final AtomicReference<Double> confidence = new AtomicReference<>(0.99);
    final List<RouteCandidate> candidates = List.of(RouteCandidate.of("v", "extractor"), RouteCandidate.of("v", "coder"),
            RouteCandidate.of("v", "base"));

    static PricingProperties.ModelRate rate(String r) {
        return new PricingProperties.ModelRate(new BigDecimal(r), new BigDecimal(r));
    }

    QualityPolicyDocument.Profile profile(String id, boolean dflt, String source, String classifier, List<String> tasks,
                                          String... qualified) {
        return new QualityPolicyDocument.Profile(id, "support", dflt, new QualityPolicyDocument.Rubric("r", "1"), "base",
                List.of(), List.of(), new QualityPolicyDocument.Hints("none", tasks),
                new QualityPolicyDocument.Pipeline(source, classifier), new QualityPolicyDocument.Exploration(0.0),
                java.util.Arrays.stream(qualified).map(m -> new QualityPolicyDocument.Qualified(m, "v1",
                        UUID.randomUUID().toString(), "s", RegistryDigests.of(registry.snapshot().entry(m)),
                        NOW.plus(Duration.ofDays(1)))).toList());
    }

    void install(String classifierVersion) {
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW.plus(Duration.ofDays(2)), List.of(
                profile("dflt", true, "group_default", null, List.of()),
                profile("extract", false, "jev", classifierVersion, List.of("extract"), "extractor"),
                profile("code", false, "jev", classifierVersion, List.of("code"), "coder")));
        snapshot.install(new QualityPolicyVersion(1, dev.pointsman.gateway.quality.QualityTestPolicies.canonical(doc, registry.snapshot()), "s", doc.expiresAt(), "t", "t", null));
    }

    void jev(String... overrides) throws Exception {
        JevProperties props = JevRoutingTest.properties(overrides);
        strategy.setJev(props, new JevClassifier(props, bytes -> {
            calls.incrementAndGet();
            return JevRoutingTest.reply(JevRoutingTest.response(answer.get(), confidence.get()));
        }, new com.fasterxml.jackson.databind.ObjectMapper(), new SimpleMeterRegistry()));
    }

    RoutingContext ctx(String tenant, JevAssessment.Memo memo) {
        return RoutingContext.of("support", tenant, List.of(new ChatMessage("user", "pull the invoice total out of this")),
                null, "support", memo);
    }

    QualityRouteConstraint constraint(String tenant) {
        return strategy.constraintFor(ctx(tenant, new JevAssessment.Memo()), candidates);
    }

    @Test
    void aq45_aJevLabelChoosesTheProfileAndOnlyThatProfilesQualifiedSet() throws Exception {
        install("jev-1.13.0");
        jev();
        JevAssessment.Memo memo = new JevAssessment.Memo();
        var c = strategy.constraintFor(ctx("tenant-a", memo), candidates);
        var d = strategy.select(ctx("tenant-a", memo), candidates);
        assertThat(c.profileId()).isEqualTo("extract");
        assertThat(c.profileReason()).isEqualTo("jev:extract");
        assertThat(d.candidate().model()).isEqualTo("extractor");
        assertThat(calls.get()).isEqualTo(1);                       // one classifier call per request, memoised
    }

    @Test
    void aq45_aConfidentMisclassificationStaysInsideTheWrongProfilesOwnEligibility() throws Exception {
        install("jev-1.13.0");
        jev();
        answer.set("code");                                         // an extraction task labelled code, confidently
        var c = constraint("tenant-a");
        assertThat(c.profileId()).isEqualTo("code");
        assertThat(c.qualified()).containsExactly("coder");         // never extract's "extractor", never anything new
        assertThat(c.permits(RouteCandidate.of("v", "extractor"))).isFalse();
    }

    @Test
    void abstentionAndATenantNotOptedInFallToTheDefaultWithTheirReason() throws Exception {
        install("jev-1.13.0");
        jev();
        confidence.set(0.2);                                        // below minimum-confidence: abstain
        assertThat(constraint("tenant-a").profileReason()).startsWith("jev_low");
        assertThat(constraint("tenant-a").profileId()).isEqualTo("dflt");
        confidence.set(0.99);
        assertThat(constraint("tenant-z").profileReason()).isEqualTo("jev_tenant_not_allowed");
        assertThat(constraint("tenant-z").profileId()).isEqualTo("dflt");
    }

    @Test
    void aClassifierVersionTheEvidenceWasNotGatheredWithCannotSelectTheProfile() throws Exception {
        QualityPolicySnapshot other = new QualityPolicySnapshot(Mockito.mock(QualityPolicyVersionRepository.class),
                QualityProperties.defaults(), null);
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW.plus(Duration.ofDays(2)), List.of(
                profile("dflt", true, "group_default", null, List.of()),
                profile("extract", false, "jev", "jev-0.9.0", List.of("extract"), "extractor")));
        other.install(new QualityPolicyVersion(1, dev.pointsman.gateway.quality.QualityTestPolicies.canonical(doc, registry.snapshot()), "s", doc.expiresAt(), "t", "t", null));
        QualityGuardedStrategy s = new QualityGuardedStrategy(other, registry, QualityLabelCounts.NONE, null, Instant::now,
                () -> RandomGenerator.of("L64X128MixRandom"));
        JevProperties props = JevRoutingTest.properties();
        s.setJev(props, new JevClassifier(props, bytes -> JevRoutingTest.reply(JevRoutingTest.response("extract", 0.99)),
                new com.fasterxml.jackson.databind.ObjectMapper(), new SimpleMeterRegistry()));
        var c = s.constraintFor(ctx("tenant-a", new JevAssessment.Memo()), candidates);
        assertThat(c.profileId()).isEqualTo("dflt");
        assertThat(c.profileReason()).isEqualTo("classifier_version_mismatch");
    }

    @Test
    void withoutAClassifierTheDefaultAppliesAndNothingIsCalled() {
        install("jev-1.13.0");
        var c = constraint("tenant-a");
        assertThat(c.profileId()).isEqualTo("dflt");
        assertThat(c.profileReason()).isEqualTo("jev_unavailable");
        assertThat(calls.get()).isZero();
    }

    @Test
    void theSameProfileReachedByJevOrByDefaultIsADifferentPipeline() throws Exception {
        install("jev-1.13.0");
        var byDefault = constraint("tenant-a");
        jev();
        answer.set("unknown");
        var abstained = constraint("tenant-a");
        assertThat(byDefault.profileId()).isEqualTo(abstained.profileId());
        assertThat(byDefault.pipelineDigest()).isNotEqualTo(abstained.pipelineDigest());
    }

    @Test
    void aRequestDeclaringToolsIsSkippedByTheMemoNotClassified() throws Exception {
        install("jev-1.13.0");
        jev();
        JevAssessment.Memo memo = new JevAssessment.Memo();
        memo.resolveSkip(JevReason.TOOLS_DECLARED);
        var c = strategy.constraintFor(ctx("tenant-a", memo), candidates);
        assertThat(c.profileReason()).isEqualTo("jev_tools_declared");
        assertThat(calls.get()).isZero();
    }
}
