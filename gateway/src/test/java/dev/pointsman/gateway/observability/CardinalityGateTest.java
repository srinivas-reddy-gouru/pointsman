package dev.pointsman.gateway.observability;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.cache.WithSemanticCache;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * MECHANICAL GATE (a): the cardinality allow-list — ArchUnit-for-cardinality, a permanent suite
 * member, not a one-off.
 *
 * <p>Why this exists: unbounded metric labels are how a metrics endpoint becomes the incident.
 * LiteLLM shipped per-key/per-user Prometheus labels and production {@code /metrics} responses
 * reached <b>34&nbsp;MB</b> (LiteLLM #13644); scraping it took the service down with it. The rule
 * this gate enforces: every gateway meter's tag KEYS must come from the explicit allow-list below
 * — bounded vocabularies only (model catalog, provider set, strategy names, outcome enums) —
 * and per-request/per-principal identifiers (tenant, key, user, request id, decision id, trace id)
 * are forbidden as metric labels on ANY meter. Those belong on spans and log lines, never labels.
 *
 * <p>Adding a new tag key is a deliberate act: extend the allow-list in the same PR that adds the
 * meter, with the boundedness argument in review.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@WithOtelTracing   // tracing + metrics active together — the deployed shape
@WithSemanticCache
class CardinalityGateTest {

    /** Tag keys our meters may use — every value space is bounded by construction. */
    private static final Set<String> ALLOWED_TAG_KEYS = Set.of(
            "model",        // bounded by the model catalog
            "provider",     // bounded by the provider set
            "arm",          // provider:model — bounded by the candidate catalog
            "strategy",     // routing strategy names (code constants)
            "provenance",   // the 1c decision-provenance vocabulary (5 values)
            "mode",         // learned/static, enforce/monitor — enums
            "source",       // cache tiers: HIT-L1 / HIT-L2
            "reason",       // drop reasons — code constants
            "stage",        // guardrail stage input/output, AND the gateway.stage seam names
            "name",         // guardrail rule names — configuration-bounded
            "op",           // cache L2 op names — code constants
            "dimension",    // rate-limit dimensions — enum
            "scope",        // rate-limit scope kinds (org/app/user/key — the KIND, never the id)
            "outcome",      // generic outcome enums
            "result",       // generic result enums
            "error",        // exception class simple names — code-bounded
            "modality",     // cache modality — the Modality enum (text/image/audio/document)
            "hit_type",     // cache hit tier — l1/l2 (CacheHitSampler)
            "kind"          // tokens_saved kind — prompt/completion/total (code constants)
    );

    /** Identifier-shaped keys that must never label a meter, whatever the prefix. */
    private static final Set<String> FORBIDDEN_TAG_KEYS = Set.of(
            "tenant", "tenant_id", "tenantid", "org", "org_id",
            "key", "key_id", "api_key", "apikey",
            "user", "user_id", "userid",
            "request_id", "requestid", "request",
            "decision_id", "decisionid",
            "trace_id", "traceid", "span_id", "spanid",
            "session", "session_id");

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
        // Bandit ON so the bandit/reward meter families exist and get walked too.
        registry.add("pointsman.bandit.enabled", () -> "true");
        registry.add("pointsman.bandit.policy-service-url", () -> "http://localhost:1");
        registry.add("pointsman.routing.groups.chat-bandit.strategy", () -> "bandit");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].provider", () -> "openai");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].model", () -> "gpt-4o-mini");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].weight", () -> "1");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired MeterRegistry meters;

    @Test
    void everyGatewayMeterTagKeyIsOnTheAllowListAndNoMeterCarriesIdentifiers() {
        simulateTraffic();

        Map<String, Set<String>> offenders = new TreeMap<>();
        Map<String, Set<String>> identifierOffenders = new TreeMap<>();

        for (Meter meter : meters.getMeters()) {
            String name = meter.getId().getName();
            for (Tag tag : meter.getId().getTags()) {
                String key = tag.getKey();
                // Rule 2 first — identifiers are forbidden on EVERY meter, any prefix.
                if (FORBIDDEN_TAG_KEYS.contains(key.toLowerCase(java.util.Locale.ROOT))) {
                    identifierOffenders.computeIfAbsent(name, n -> new TreeSet<>()).add(key);
                }
                // Rule 1 — our own namespace must use only allow-listed keys.
                if (name.startsWith("gateway.") && !ALLOWED_TAG_KEYS.contains(key)) {
                    offenders.computeIfAbsent(name, n -> new TreeSet<>()).add(key);
                }
            }
        }

        assertThat(identifierOffenders)
                .as("identifier-shaped tag keys found on meters (the 34MB-/metrics failure class): %s",
                        identifierOffenders)
                .isEmpty();
        assertThat(offenders)
                .as("gateway.* meters with tag keys OFF the allow-list — either rename to a bounded "
                        + "vocabulary key or extend the allow-list deliberately (with the boundedness "
                        + "argument): %s", offenders)
                .isEmpty();
    }

    /** Sync + streaming + cache-hit + bandit + error — light traffic over every counting path. */
    private void simulateTraffic() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":4,"total_tokens":14}}""")));

        chat("gpt-4o-mini", "cardinality sync one", false);
        chat("chat-bandit", "cardinality bandit one", false);
        chat("gpt-4o-mini", "cardinality hit pair", false);
        chat("gpt-4o-mini", "cardinality hit pair", false);     // HIT-L1

        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream")
                .withBody("data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hi\"},"
                        + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")));
        chat("gpt-4o-mini", "cardinality streaming one", true);

        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withHeader("Content-Type", "application/json")
                .withBody("{\"error\":{\"message\":\"boom\"}}")));
        chat("gpt-4o-mini", "cardinality error one", false);    // exercises failure counters
    }

    private void chat(String model, String content, boolean stream) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", content)),
                        "stream", stream), headers), String.class);
    }
}
