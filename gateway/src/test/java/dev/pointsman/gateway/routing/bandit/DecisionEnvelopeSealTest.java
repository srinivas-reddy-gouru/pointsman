package dev.pointsman.gateway.routing.bandit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-2's seal: what the envelope proves, what it refuses, and what it deliberately does not hide.
 */
class DecisionEnvelopeSealTest {

    private static final String PEPPER = "estate-pepper-not-a-real-one";
    private final DecisionEnvelopeSeal seal = new DecisionEnvelopeSeal(PEPPER, 15);
    private final UUID owner = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

    private DecisionEnvelope decision() {
        return new DecisionEnvelope("gw-m2-1", "tenant-42:code|rc=quality_cost",
                "anthropic:claude-haiku-4-5", BanditStrategy.PROVENANCE_POSTERIOR,
                "4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", true,
                System.currentTimeMillis());
    }

    @Test
    void signedContextSurvivesAnotherInstancesFeedback() {
        var original = decision();
        var context = dev.pointsman.gateway.routing.strategy.DecisionContext.of("code", 1234);
        var contextual = new DecisionEnvelope(original.decisionId(), original.samplingKey(), original.armId(),
                original.provenance(), original.traceId(), original.spanId(), original.sampled(),
                original.issuedAtMs(), context);
        String wire = seal.seal(contextual, owner).orElseThrow();
        var opened = seal.open(wire, owner);
        assertThat(opened.ok()).isTrue();
        assertThat(opened.envelope().decisionContext().logPromptLength()).isEqualTo(context.logPromptLength());
        assertThat(opened.envelope().decisionContext().x()).containsExactly(context.x());
    }

    @Test
    @DisplayName("the facts survive the round trip, and the id is readable before verification")
    void roundTrip() {
        String wire = seal.seal(decision(), owner).orElseThrow();

        assertThat(DecisionEnvelope.looksLikeEnvelope(wire)).isTrue();
        assertThat(DecisionEnvelope.unverifiedDecisionId(wire)).contains("gw-m2-1");

        DecisionEnvelopeSeal.Opened opened = seal.open(wire, owner);
        assertThat(opened.ok()).isTrue();
        assertThat(opened.envelope().decisionId()).isEqualTo("gw-m2-1");
        assertThat(opened.envelope().samplingKey()).isEqualTo("tenant-42:code|rc=quality_cost");
        assertThat(opened.envelope().armId()).isEqualTo("anthropic:claude-haiku-4-5");
        assertThat(opened.envelope().provenance()).isEqualTo(BanditStrategy.PROVENANCE_POSTERIOR);
        assertThat(opened.envelope().traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(opened.envelope().sampled()).isTrue();
    }

    @Test
    @DisplayName("the owning key is BOUND not carried: another key cannot verify, and no key id is in the payload")
    void ownershipIsBoundIntoTheSignature() {
        String wire = seal.seal(decision(), owner).orElseThrow();

        assertThat(seal.open(wire, UUID.randomUUID()).verdict())
                .as("a rating from a key that did not make the decision (NEW-1, by signature)")
                .isEqualTo(DecisionEnvelopeSeal.Verdict.BAD_SIGNATURE);
        assertThat(seal.open(wire, null).verdict())
                .as("anonymous submitters can never claim a decision")
                .isEqualTo(DecisionEnvelopeSeal.Verdict.BAD_SIGNATURE);

        String payload = new String(DecisionEnvelope.payloadOf(wire).orElseThrow(),
                java.nio.charset.StandardCharsets.UTF_8);
        assertThat(payload)
                .as("the key row id is an input to the signature, never a disclosed field")
                .doesNotContain(owner.toString());
    }

    @Test
    @DisplayName("an anonymous decision is never sealed, so it can never be rewarded")
    void anonymousDecisionsAreNotSealed() {
        assertThat(seal.seal(decision(), null)).isEmpty();
    }

    @Test
    @DisplayName("a tampered payload, a foreign pepper and a malformed string are all refused")
    void tamperingIsRefused() {
        String wire = seal.seal(decision(), owner).orElseThrow();
        String[] parts = wire.split("\\.");
        String swappedArm = new String(DecisionEnvelope.payloadOf(wire).orElseThrow(),
                java.nio.charset.StandardCharsets.UTF_8).replace("claude-haiku-4-5", "gpt-4o-mini");
        String forged = DecisionEnvelope.VERSION + "."
                + java.util.Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(swappedArm.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                + "." + parts[2];

        assertThat(seal.open(forged, owner).verdict()).isEqualTo(DecisionEnvelopeSeal.Verdict.BAD_SIGNATURE);
        assertThat(new DecisionEnvelopeSeal("a-different-pepper", 15).open(wire, owner).verdict())
                .isEqualTo(DecisionEnvelopeSeal.Verdict.BAD_SIGNATURE);
        assertThat(seal.open(DecisionEnvelope.VERSION + ".not-base64!.x", owner).verdict())
                .isEqualTo(DecisionEnvelopeSeal.Verdict.MALFORMED);
        assertThat(seal.open("gw-m2-1", owner).verdict())
                .as("a bare decision id is not an envelope - the memo route, not a refusal")
                .isEqualTo(DecisionEnvelopeSeal.Verdict.NOT_AN_ENVELOPE);
    }

    @Test
    @DisplayName("an envelope older than the decision memory's TTL is refused, so removing the memo grants no immortality")
    void ageIsBounded() {
        DecisionEnvelope old = new DecisionEnvelope("gw-m2-old", "tenant-42:code", "openai:gpt-4o-mini",
                BanditStrategy.PROVENANCE_POSTERIOR, null, null, false,
                System.currentTimeMillis() - java.time.Duration.ofMinutes(16).toMillis());
        String wire = seal.seal(old, owner).orElseThrow();

        assertThat(seal.open(wire, owner).verdict()).isEqualTo(DecisionEnvelopeSeal.Verdict.EXPIRED);
        assertThat(new DecisionEnvelopeSeal(PEPPER, 30).open(wire, owner).ok())
                .as("the bound is the configured memory TTL, not a constant")
                .isTrue();
    }

    @Test
    @DisplayName("v3: the decision time is signed beside the seal time, and can never follow it")
    void theDecisionTimeIsSignedAndNeverAfterTheSeal() {
        long sealed = System.currentTimeMillis();
        DecisionEnvelope d = new DecisionEnvelope("gw-v3", "tenant-42:code|ls=ts2", "openai:gpt-4o-mini",
                BanditStrategy.PROVENANCE_POSTERIOR, null, null, false, sealed, null, sealed - 42_000);
        String wire = seal.seal(d, owner).orElseThrow();
        assertThat(wire).startsWith("v3.");
        assertThat(seal.open(wire, owner).envelope().decisionAtMs()).isEqualTo(sealed - 42_000);
        DecisionEnvelope impossible = new DecisionEnvelope("gw-v3x", "tenant-42:code|ls=ts2", "openai:gpt-4o-mini",
                BanditStrategy.PROVENANCE_POSTERIOR, null, null, false, sealed, null, sealed + 1);
        assertThat(seal.open(seal.seal(impossible, owner).orElseThrow(), owner).verdict())
                .as("a decision made after its envelope was sealed is not a decision this gateway recorded")
                .isEqualTo(DecisionEnvelopeSeal.Verdict.MALFORMED);
    }

    @Test
    @DisplayName("without a pepper nothing is sealed - correlation falls back to the local memo")
    void noPepperNoEnvelope() {
        DecisionEnvelopeSeal none = new DecisionEnvelopeSeal("", 15);
        assertThat(none.available()).isFalse();
        assertThat(none.seal(decision(), owner)).isEmpty();
    }
}
