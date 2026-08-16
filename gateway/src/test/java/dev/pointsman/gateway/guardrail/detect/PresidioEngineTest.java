package dev.pointsman.gateway.guardrail.detect;

import dev.pointsman.gateway.guardrail.ExternalCallTransport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * GR-5 unit pins — deterministic fake transports (no HTTP):
 * <ul>
 *   <li><b>M-SPAN-RIGHT-TO-LEFT</b> — the multi-entity fixture with adjacent AND overlapping spans,
 *       asserting the EXACT final string. Ascending-order replacement corrupts every later offset
 *       the moment the first replacement changes the length — the mutation reddens this fixture.</li>
 *   <li><b>M-MAPPING-EXPLICIT</b> — the outbound analyzer request names exactly the mapped
 *       entities (+ verbatim extra-entities), never analyze-everything-and-filter.</li>
 *   <li><b>M-MALFORMED-IS-COULDNT-RUN</b> — an unparseable / non-array analyzer response throws
 *       (GR-1's path), never a silent no-findings.</li>
 * </ul>
 */
class PresidioEngineTest {

    private static PresidioEngine engine(ExternalCallTransport transport) {
        return new PresidioEngine(transport, null, "https://presidio.local/analyze", "", null, 1_000);
    }

    @Test
    @DisplayName("M-SPAN-RIGHT-TO-LEFT: adjacent + overlapping spans replace to the EXACT expected string")
    void spanReplacementIsRightToLeftWithOverlapDrop() {
        //             0123456789012345678901234567890123456789
        String text = "mail a@b.co now 555-121-2222 ok";
        // spans: email [5,11) ; phone [16,28) ; an OVERLAPPING span [18,25) (inside the phone —
        // must be dropped, first-kept-wins in DESC-start order) ; adjacent zero-gap span? phone ends 28,
        // " ok" from 28 — a span [28,31) adjacent to the phone (no overlap → replaced).
        ExternalCallTransport fake = (u, hn, hv, body, t) -> """
                [ {"entity_type":"EMAIL_ADDRESS","start":5,"end":11,"score":0.9},
                  {"entity_type":"PHONE_NUMBER","start":16,"end":28,"score":0.8},
                  {"entity_type":"US_SSN","start":18,"end":25,"score":0.7},
                  {"entity_type":"PERSON","start":28,"end":31,"score":0.6} ]""";

        PiiPatterns.RedactionResult r = engine(fake).redact(text,
                Set.of(PiiPatterns.Type.EMAIL, PiiPatterns.Type.PHONE));

        assertThat(r.text()).as("exact final string: overlap dropped, right-to-left offsets intact")
                .isEqualTo("mail [REDACTED_EMAIL] now [REDACTED_PHONE][REDACTED_PERSON]");
        assertThat(r.count()).as("3 replaced (the overlapping US_SSN span dropped)").isEqualTo(3);
        assertThat(r.changed()).isTrue();
    }

    @Test
    @DisplayName("M-UNION-MERGE: a PARTIAL overlap redacts the union end-to-end — no detected character ever survives")
    void partialOverlapRedactsTheUnion() {
        //             0123456789012345678901
        String text = "num 555-121-2222 okay";
        // phone [4,16) + a PERSON span [12,21) partially overlapping it: the union [4,21) must be
        // redacted whole under the leftmost winner's label — a dropped partial would ship "okay",
        // the tail of an entity Presidio detected.
        ExternalCallTransport fake = (u, hn, hv, body, t) -> """
                [ {"entity_type":"PHONE_NUMBER","start":4,"end":16,"score":0.9},
                  {"entity_type":"PERSON","start":12,"end":21,"score":0.6} ]""";

        PiiPatterns.RedactionResult r = engine(fake).redact(text, Set.of(PiiPatterns.Type.PHONE));

        assertThat(r.text()).as("the union, end to end, under the leftmost winner's label")
                .isEqualTo("num [REDACTED_PHONE]");
        assertThat(r.text()).doesNotContain("okay").doesNotContain("222");
        assertThat(r.count()).as("one merged region = one disclosed entity").isEqualTo(1);
    }

    @Test
    @DisplayName("M-MAPPING-EXPLICIT: the analyzer request names exactly the mapped entities (+ verbatim extras)")
    void requestNamesExactlyTheMappedEntities() {
        AtomicReference<String> sent = new AtomicReference<>();
        ExternalCallTransport capture = (u, hn, hv, body, t) -> { sent.set(body); return "[]"; };

        engine(capture).redact("some text",
                Set.of(PiiPatterns.Type.EMAIL, PiiPatterns.Type.CREDIT_CARD));

        assertThat(sent.get())
                .contains("\"EMAIL_ADDRESS\"").contains("\"CREDIT_CARD\"")
                .doesNotContain("US_SSN").doesNotContain("PHONE_NUMBER")
                .as("the request asks for what we want — never analyze-everything-and-filter");
        assertThat(sent.get()).contains("\"language\":\"en\"").contains("some text");
    }

    @Test
    @DisplayName("M-MALFORMED-IS-COULDNT-RUN: unparseable / non-array analyzer responses throw, never silent no-findings")
    void malformedResponsesThrow() {
        assertThatThrownBy(() -> engine((u, hn, hv, b, t) -> "not json").redact("x", Set.of(PiiPatterns.Type.EMAIL)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> engine((u, hn, hv, b, t) -> "{\"weird\":true}").redact("x", Set.of(PiiPatterns.Type.EMAIL)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("array");
        // and a transport failure propagates as-is (GR-1's path decides)
        assertThatThrownBy(() -> engine((u, hn, hv, b, t) -> {
            throw new IllegalStateException("external call failed: SocketTimeoutException");
        }).redact("x", Set.of(PiiPatterns.Type.EMAIL))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("detect maps the first analyzer span back to our type (block mode)")
    void detectMapsBack() {
        ExternalCallTransport fake = (u, hn, hv, b, t) ->
                "[{\"entity_type\":\"US_SSN\",\"start\":0,\"end\":11,\"score\":0.9}]";
        assertThat(engine(fake).detect("123-45-6789",
                Set.of(PiiPatterns.Type.SSN, PiiPatterns.Type.EMAIL)))
                .contains(PiiPatterns.Type.SSN);
        assertThat(engine((u, hn, hv, b, t) -> "[]").detect("clean", Set.of(PiiPatterns.Type.SSN)))
                .isEmpty();
    }

    @Test
    @DisplayName("the GR-4 latency metric is recorded per analyzer call, on the shared external-duration timer")
    void latencyMetricRecordedPerCall() {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        PresidioEngine e = new PresidioEngine((u, hn, hv, b, t) -> "[]", null,
                "https://presidio.local/analyze", "", null, 1_000, meters);
        e.redact("some text", Set.of(PiiPatterns.Type.EMAIL));
        var timer = meters.find("gateway.guardrail.external.duration").tag("name", "pii").timer();
        assertThat(timer).as("a slow analyzer must be visible before it becomes a timeout storm").isNotNull();
        assertThat(timer.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("empty text and unmappable type sets make ZERO analyzer calls")
    void degenerateInputsMakeNoCalls() {
        AtomicInteger calls = new AtomicInteger();
        ExternalCallTransport counting = (u, hn, hv, b, t) -> { calls.incrementAndGet(); return "[]"; };
        PresidioEngine e = engine(counting);
        assertThat(e.redact("", Set.of(PiiPatterns.Type.EMAIL)).changed()).isFalse();
        assertThat(e.redact(null, Set.of(PiiPatterns.Type.EMAIL)).changed()).isFalse();
        assertThat(calls.get()).isZero();
    }
}
