package dev.pointsman.gateway.observability;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.guardrail.Guardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.Organization;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * O-4 — guardrail outcomes as SemConv GenAI <b>evaluation</b> signals on the trace (representation, not
 * detection: the outcomes already exist via {@code auditor.record}; O-4 makes them legible). A blocked
 * request's guardrail span carries a {@code gen_ai.evaluation.result} event with
 * {@code score.label=blocked} + the rule name AND is error-marked (the 400 is legible in the trace, not
 * a silent stop); a redacted request → {@code label=redacted}; a clean pass → no evaluation event
 * (absence = passed; the denominator is the bounded evaluations counter, not one event per no-op).
 *
 * <p><b>Mutation (flip-to-red):</b> remove the {@code emitEvaluation(g, "blocked")} call in
 * {@code enforceOrFlag} → {@link #aBlockedRequestIsLegibleAsAnEvaluationEvent()} reddens.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@WithOtelTracing
class ObservabilityO4EvaluationTest {

    static final String BLOCK_TRIGGER = "BLOCKME";
    static final String REDACT_TRIGGER = "REDACTME";

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
    }

    /** Two ENFORCE input probes: one blocks on a trigger phrase, one redacts on another. Content-marker
     *  driven so each scenario fires exactly one outcome; the block (order 10) runs before redact (20). */
    @TestConfiguration
    static class ProbeGuardrails {
        @Bean
        Guardrail o4BlockProbe() {
            return new Guardrail() {
                @Override public String name() { return "o4-block-probe"; }
                @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
                @Override public int order() { return 10; }
                @Override public GuardrailDecision inspect(GuardrailContext ctx) {
                    return text(ctx).contains(BLOCK_TRIGGER)
                            ? new GuardrailDecision.Block("content_policy", "blocked by probe")
                            : GuardrailDecision.ALLOW;
                }
            };
        }

        @Bean
        Guardrail o4RedactProbe() {
            return new Guardrail() {
                @Override public String name() { return "o4-redact-probe"; }
                @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
                @Override public int order() { return 20; }
                @Override public GuardrailDecision inspect(GuardrailContext ctx) {
                    // request() != null is what makes the ENFORCE redact branch fire; the probe need not
                    // actually alter content to exercise the representation path.
                    return text(ctx).contains(REDACT_TRIGGER)
                            ? new GuardrailDecision.Redact(ctx.request(), null)
                            : GuardrailDecision.ALLOW;
                }
            };
        }

        private static String text(GuardrailContext ctx) {
            return ctx.request().messages().stream()
                    .map(m -> m.content() == null ? "" : m.content())
                    .reduce("", (a, b) -> a + " " + b);
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;

    private String rawKey;

    @BeforeEach
    void reset() {
        OtelTestSpanConfig.reset();
        String orgName = "O4 Eval IT " + System.nanoTime();
        Organization org = admin.createOrganization(orgName, IdentityAdminService.LimitSpec.NONE);
        rawKey = admin.issueKey(new KeySpec(orgName, null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null)).rawKey();
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"served"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":9,"total_tokens":19}}""")));
    }

    @Test
    void aBlockedRequestIsLegibleAsAnEvaluationEvent() {
        ResponseEntity<String> res = chat("please " + BLOCK_TRIGGER + " now");
        assertThat(res.getStatusCode().value()).as("the block is enforced (400)").isEqualTo(400);

        SpanData guardrail = awaitGuardrailInputSpan();
        EvalEvent eval = evaluationEvent(guardrail);
        assertThat(eval).as("the block carries a gen_ai.evaluation.result event").isNotNull();
        assertThat(eval.name).isEqualTo("o4-block-probe");
        assertThat(eval.label).isEqualTo("blocked");
        assertThat(str(guardrail, "pointsman.guardrail.mode")).isEqualTo("enforce");
        // The 400 is legible: the guardrail span is error-marked (in() error-marks on the block throw).
        assertThat(guardrail.getStatus().getStatusCode())
                .as("a block error-marks the guardrail span — not a silent 400").isEqualTo(StatusCode.ERROR);
    }

    @Test
    void aRedactedRequestCarriesTheRedactedLabel() {
        ResponseEntity<String> res = chat("please " + REDACT_TRIGGER + " this");
        assertThat(res.getStatusCode().value()).as("a redact does not block — request serves").isEqualTo(200);

        SpanData guardrail = awaitGuardrailInputSpan();
        EvalEvent eval = evaluationEvent(guardrail);
        assertThat(eval).as("the redact carries a gen_ai.evaluation.result event").isNotNull();
        assertThat(eval.name).isEqualTo("o4-redact-probe");
        assertThat(eval.label).isEqualTo("redacted");
    }

    @Test
    void aCleanRequestEmitsNoEvaluationEvent() {
        ResponseEntity<String> res = chat("a perfectly ordinary request");
        assertThat(res.getStatusCode().value()).isEqualTo(200);

        SpanData guardrail = awaitGuardrailInputSpan();
        assertThat(guardrail.getEvents().stream().map(EventData::getName))
                .as("a clean pass emits no evaluation event (absence = passed)")
                .doesNotContain("gen_ai.evaluation.result");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private record EvalEvent(String name, String label) { }

    /** The evaluation event's searchable values ride as span tags (the declared facade posture). */
    private EvalEvent evaluationEvent(SpanData span) {
        boolean present = span.getEvents().stream()
                .anyMatch(e -> e.getName().equals("gen_ai.evaluation.result"));
        return present ? new EvalEvent(str(span, "gen_ai.evaluation.name"),
                str(span, "gen_ai.evaluation.score.label")) : null;
    }

    private SpanData awaitGuardrailInputSpan() {
        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().equals("guardrail.input"), Duration.ofSeconds(5));
        return spans.stream().filter(s -> s.getName().equals("guardrail.input"))
                .findFirst().orElseThrow();
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>("""
                        {"model":"gpt-4o-mini","messages":[{"role":"user","content":"%s"}]}"""
                        .formatted(content), headers), String.class);
    }

    private static String str(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}
