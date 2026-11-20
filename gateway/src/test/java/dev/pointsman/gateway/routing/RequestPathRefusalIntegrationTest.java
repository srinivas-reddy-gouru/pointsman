package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProvider;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import dev.pointsman.gateway.tenancy.ProviderDispatch;
import dev.pointsman.gateway.tenancy.ProviderDispatchRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two request-path refusals, over the real filter chain, strategy, ladder and dispatch journal.
 *
 * <ol>
 *   <li>A prompt that fits the window while prompt + max_tokens exceeds it by ONE token is the documented
 *       422 {@code context_length_exceeded} (docs/gateway-controls.md; {@link ContextFit}). It used to be a 500:
 *       the capability filter (order 10, same as the constraint filter, ahead of it by bean registration order)
 *       applies the same context rule through {@link PipelineContext#eligible} and silently emptied the set, the
 *       constraint filter saw nothing to refuse, and the priority strategy indexed an empty list.</li>
 *   <li>A provider whose credential cannot be resolved (its env var is unset) fails inside the adapter before a
 *       byte leaves the gateway. Its dispatch row must say NOT_SENT, not ERROR_RESPONSE: the latter claims a send
 *       the provider answered.</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class RequestPathRefusalIntegrationTest {

    private static final String ECHO = """
            {"id":"c","object":"chat.completion",
             "model":"{{jsonPath request.body '$.model'}}",
             "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    private static final int WINDOW = 2_000;

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws java.io.IOException {
        // The durable journal is what writes provider_dispatches; without a directory no dispatch is recorded at all.
        var journal = java.nio.file.Files.createTempDirectory("pointsman-refusal-journal-");
        registry.add("pointsman.usage.journal-directory", journal::toString);
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;
    @Autowired TokenEstimator estimator;
    @Autowired ProviderDispatchRepository dispatchRows;
    @Autowired io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;
    @Autowired CooldownCache cooldownCache;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void reset() {
        providerMock.resetAll();
        circuitBreakers.getAllCircuitBreakers().forEach(
                io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        cooldownCache.clearAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(ECHO)));
    }

    // ── Suspect 1: one token over the shared window ────────────────────────────────

    @Test
    void oneTokenOverTheSharedWindowIsTheTypedContextRefusalNeverA500() throws Exception {
        RegistryFixture.registry().model("m-window").context(WINDOW).done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-window").issue(admin);
        String content = "window " + UUID.randomUUID();
        long prompt = promptEstimate("m-window", content);
        assertThat(prompt).as("the prompt alone fits").isLessThan(WINDOW);

        // The control: exactly at the window is admitted and served. Without it the refusal below proves nothing.
        ResponseEntity<String> fits = chat(key, "m-window", content, (int) (WINDOW - prompt));
        assertThat(fits.getStatusCode().value()).as("prompt + max_tokens == window (body: %s)", fits.getBody())
                .isEqualTo(200);

        ResponseEntity<String> over = chat(key, "m-window", content, (int) (WINDOW - prompt + 1));
        assertThat(over.getStatusCode().value())
                .as("one token over is the documented 422, never a 500 (body: %s)", over.getBody())
                .isEqualTo(422);
        assertThat(json.readTree(over.getBody()).path("error").path("code").asText())
                .isEqualTo("context_length_exceeded");
        providerMock.verify(1, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));   // only the control
    }

    // ── Suspect 2: an unresolvable credential is not a send ─────────────────────────

    @Test
    void anUnresolvableCredentialIsRecordedNotSentNeverAsAnAnsweredSend() throws Exception {
        String providerName = "nokey-" + UUID.randomUUID().toString().substring(0, 8);
        RegistryFixture.registry().model("m-other").done()
                .install(providerRepo, modelRepo, modelRegistry);
        RegistryProvider row = new RegistryProvider(providerName, "openai_compatible");
        row.setBaseUrl(providerMock.baseUrl());
        row.setCredentialRef("env:POINTSMAN_TEST_DELIBERATELY_UNSET_" + UUID.randomUUID().toString()
                .replace("-", "").toUpperCase());
        row.setEnabled(true);
        row = providerRepo.save(row);
        RegistryModel model = new RegistryModel(row.getId(), "m-nokey");
        model.setEnabled(true);
        model.setInputPer1k(BigDecimal.ONE);
        model.setOutputPer1k(BigDecimal.ONE);
        modelRepo.save(model);
        modelRegistry.reload();
        String key = ScopeChainFixture.chain().key("m-nokey").issue(admin);

        ResponseEntity<String> res = chat(key, "m-nokey", "nokey " + UUID.randomUUID(), 16);

        assertThat(res.getStatusCode().is5xxServerError()).as("body: %s", res.getBody()).isTrue();
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));   // nothing left

        List<ProviderDispatch> sends = List.of();
        long deadline = System.currentTimeMillis() + 10_000;
        while (sends.isEmpty() && System.currentTimeMillis() < deadline) {
            sends = dispatchRows.findAll().stream().filter(d -> providerName.equals(d.getProvider())).toList();
            if (sends.isEmpty()) Thread.sleep(200);
        }
        Thread.sleep(500);   // a repeated refusal would land its own row: give it the retry's wait to appear
        sends = dispatchRows.findAll().stream().filter(d -> providerName.equals(d.getProvider())).toList();
        assertThat(sends).as("the refused attempt is recorded once: a gateway-side refusal is not repeated")
                .hasSize(1);
        assertThat(sends).extracting(ProviderDispatch::getOutcome)
                .as("a send that never left is NOT_SENT; ERROR_RESPONSE would claim the provider answered it")
                .containsOnly(ProviderDispatch.Outcome.NOT_SENT);
        assertThat(sends).extracting(ProviderDispatch::getHttpStatus).containsOnlyNulls();
    }

    // ── Review 56 F1: a stored row whose destination the policy refuses is never activated ─────────

    @Test
    void aStoredRowPointingAtAForbiddenAddressIsRefusedUnsentAndUncharged() throws Exception {
        String providerName = "forbidden-" + UUID.randomUUID().toString().substring(0, 8);
        RegistryFixture.registry().model("m-other2").done().install(providerRepo, modelRepo, modelRegistry);
        // written straight to the repository: a row stored before the destination rule existed (or behind the API)
        RegistryProvider row = new RegistryProvider(providerName, "openai_compatible");
        row.setBaseUrl("http://10.255.255.1:9");   // private, not listed in the test profile; nothing listens there
        row.setCredentialRef("env:HOME");
        row.setEnabled(true);
        row = providerRepo.save(row);
        RegistryModel model = new RegistryModel(row.getId(), "m-forbidden");
        model.setEnabled(true);
        model.setInputPer1k(BigDecimal.ONE);
        model.setOutputPer1k(BigDecimal.ONE);
        modelRepo.save(model);
        modelRegistry.reload();
        String key = ScopeChainFixture.chain().key("m-forbidden").issue(admin);

        long t0 = System.nanoTime();
        ResponseEntity<String> res = chat(key, "m-forbidden", "forbidden " + UUID.randomUUID(), 16);
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertThat(res.getStatusCode().is5xxServerError()).as("body: %s", res.getBody()).isTrue();
        assertThat(ms).as("refused before any connection attempt, not after a connect timeout").isLessThan(5_000);
        List<ProviderDispatch> sends = List.of();
        long deadline = System.currentTimeMillis() + 10_000;
        while (sends.isEmpty() && System.currentTimeMillis() < deadline) {
            sends = dispatchRows.findAll().stream().filter(d -> providerName.equals(d.getProvider())).toList();
            if (sends.isEmpty()) Thread.sleep(200);
        }
        Thread.sleep(500);
        sends = dispatchRows.findAll().stream().filter(d -> providerName.equals(d.getProvider())).toList();
        assertThat(sends).as("recorded once, never retried").hasSize(1);
        assertThat(sends).extracting(ProviderDispatch::getOutcome).containsOnly(ProviderDispatch.Outcome.NOT_SENT);
        assertThat(sends).extracting(ProviderDispatch::getCostUsd).allSatisfy(c -> assertThat(c == null || c.signum() == 0).isTrue());
    }

    // ── helpers ────────────────────────────────────────────────────────────────────

    private long promptEstimate(String model, String content) throws Exception {
        ChatCompletionRequest req = json.readValue(json.writeValueAsString(Map.of("model", model,
                "messages", List.of(Map.of("role", "user", "content", content)))), ChatCompletionRequest.class);
        return estimator.promptEstimate(req);
    }

    private ResponseEntity<String> chat(String bearer, String model, String content, int maxTokens) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        headers.set("X-Cache-Control", "no-cache");   // the control must not serve the over-window twin
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model, "max_tokens", maxTokens,
                        "messages", List.of(Map.of("role", "user", "content", content))), headers), String.class);
    }
}
