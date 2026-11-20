package dev.pointsman.gateway.tenancy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Phase A — failures land in the ledger: ONE row per client request, FINAL status, the existing
 * error grammar, the uniform latency; tokens 0 / cost 0 (billed amounts — ruled, never invented).
 * Pre-identity failures record NOTHING (the boundary: no org to attribute to).
 *
 * <p>Mutations (cp-snapshot, each proven red):
 * <ul>
 *   <li>M-INVENT: the failure path writes non-zero tokens/cost → the zero assertions redden
 *       (the no-invented-data proof);</li>
 *   <li>M-DOUBLE: the handler records twice → the exactly-one-row assertion reddens (the
 *       one-row-per-request ruling, even for a request that laddered through attempts).</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=usage-ledger-failures")
@ActiveProfiles("test")
class UsageLedgerFailureTest {

    // Successor of gb3: production sends nothing again after a provider's error answer (RepeatPolicy.EVIDENCE_ONLY, pinned
    // in AmbiguousSendRuleTest and the rewritten contract tests). This class uses error answers to make the ladder hop and
    // examines what a hop does, so it installs the permissive test policy and restores production after every test.
    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.routing.ModelRouter repeatPolicyRouter;

    @org.junit.jupiter.api.BeforeEach
    void permitRepeatsForLadderMechanics() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProductionRepeatPolicy() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);
    }

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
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
    @Autowired UsageEventRepository usageEvents;

    @BeforeEach
    void reset() {
        usageEvents.deleteAll();
        providerMock.resetAll();
        // EVERY wire fails — the ladder exhausts (a 503 after real attempts).
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withBody("{\"error\":{\"message\":\"dead\"}}")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(500).withBody("{}")));
        providerMock.stubFor(post(urlPathEqualTo("/api/chat")).willReturn(aResponse()
                .withStatus(500).withBody("{}")));
    }

    @Test
    @DisplayName("ladder exhaustion (503) → exactly ONE row: final status, error grammar, latency, zero tokens/cost")
    void ladderExhaustionRecordsOneFinalRow() {
        RegistryFixture.registry()
                .model("m-a").family("f")
                .model("m-b").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().orgInherit().key("m-a", "m-b").issue(admin);

        ResponseEntity<String> res = chat(key, "m-a");
        assertThat(res.getStatusCode().value()).isEqualTo(503);

        // the recorder is @Async — await the single row
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(usageEvents.count()).isEqualTo(1));
        UsageEvent row = usageEvents.findAll().get(0);

        assertThat(row.getStatus()).as("the FINAL status the client received").isEqualTo(503);
        assertThat(row.getErrorType()).as("the existing grammar, code-first")
                .isEqualTo("all_allowed_models_unavailable");
        assertThat(row.getLatencyMs()).as("uniform receipt→committed latency").isNotNull().isPositive();
        assertThat(row.getOrgId()).as("org-attributed like any success row").isNotNull();
        assertThat(row.getApiKeyId()).isNotNull();
        // tokens 0 / cost 0 (billed amounts — a failure billed nothing; M-INVENT's target)
        assertThat(row.getTotalTokens()).isZero();
        assertThat(row.getPromptTokens()).isZero();
        assertThat(row.getCompletionTokens()).isZero();
        assertThat(row.getCostUsd()).isEqualByComparingTo("0");
        assertThat(row.getModel()).as("the final requested model — attempts stay in traces")
                .isEqualTo("m-a");
    }

    @Test
    @DisplayName("a caller error (404 model_not_found) records with its own grammar")
    void resolutionFailureRecordsWithItsCode() {
        RegistryFixture.registry().model("m-a").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().orgInherit().key("m-a").issue(admin);

        ResponseEntity<String> res = chat(key, "no-such-model");
        assertThat(res.getStatusCode().isError()).as("terminal failure (body: %s)", res.getBody()).isTrue();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(usageEvents.count()).isEqualTo(1));
        UsageEvent row = usageEvents.findAll().get(0);
        assertThat(row.getStatus()).as("the row records what the client SAW")
                .isEqualTo(res.getStatusCode().value());
        assertThat(row.getErrorType()).isNotBlank();
        assertThat(row.getTotalTokens()).isZero();
    }

    @Test
    @DisplayName("the boundary: a PRE-IDENTITY failure (bad key → 401) records NOTHING")
    void preIdentityFailureRecordsNothing() throws InterruptedException {
        ResponseEntity<String> res = chat("sk-pointsman-not-a-real-key", "m-a");
        assertThat(res.getStatusCode().value()).isEqualTo(401);

        Thread.sleep(750);   // give any (wrong) async write time to land
        assertThat(usageEvents.count()).as("no org to attribute to — no row").isZero();
    }

    private ResponseEntity<String> chat(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", "ledger " + UUID.randomUUID()))),
                        headers), String.class);
    }
}
