package dev.pointsman.gateway.routing;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import dev.pointsman.gateway.routing.bandit.RewardReporter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * T-8, REQ-S9-07 — per-attempt bandit accounting at the ONE reporting point (the controller):
 * every FAILED arm gets exactly one {@code reportFailure} with its own arm-bound capture; the
 * SERVING arm never appears in the failure stream; a total failure reports each attempted arm
 * once — never a bystander, never a double-count (the pre-slice shape penalized the strategy's
 * original pick even when a different arm produced the final error).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class LadderRewardAccountingTest {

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

    private static final String ECHO = """
            {"id":"c","object":"chat.completion",
             "model":"{{jsonPath request.body '$.model'}}",
             "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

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
    @Autowired CooldownCache cooldownCache;

    @MockBean RewardReporter rewardReporter;

    @BeforeEach
    void reset() {
        providerMock.resetAll();
        cooldownCache.clearAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(ECHO)));
    }

    private void failModel(String model) {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo(model)))
                .atPriority(1)
                .willReturn(aResponse().withStatus(500)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"boom\"}}")));
    }

    @Test
    @DisplayName("failed hop + serving arm: the failed arm is penalized ONCE; the serving arm never is")
    void failedArmPenalizedServingArmNever() {
        RegistryFixture.registry()
                .model("m-p").family("f")
                .model("m-q").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-p", "m-q").issue(admin);
        failModel("m-p");

        assertThat(chat(key, "m-p").getStatusCode().value()).isEqualTo(200);

        ArgumentCaptor<RoutingOutcome> failures = ArgumentCaptor.forClass(RoutingOutcome.class);
        verify(rewardReporter).reportFailure(failures.capture());   // exactly ONCE
        assertThat(failures.getValue().armId())
                .as("the penalty lands on the arm that FAILED").isEqualTo("openai:m-p");
    }

    @Test
    @DisplayName("caller error: NO failure reward at all — the caller's mistake teaches nothing")
    void callerErrorReportsNoPenalty() {
        RegistryFixture.registry().model("m-p").model("m-q").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-p", "m-q").issue(admin);
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-p")))
                .atPriority(1)
                .willReturn(aResponse().withStatus(400)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"content_policy violation\","
                                + "\"code\":\"content_filter\"}}")));

        assertThat(chat(key, "m-p").getStatusCode().is4xxClientError()).isTrue();

        verify(rewardReporter, never()).reportFailure(any());
    }

    @Test
    @DisplayName("total exhaustion: each attempted arm penalized exactly once — no bystander, no double-count")
    void exhaustionPenalizesEachAttemptedArmOnce() {
        RegistryFixture.registry()
                .model("m-p").family("f")
                .model("m-q").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-p", "m-q").issue(admin);
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withBody("{\"error\":{\"message\":\"dead\"}}")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(500).withBody("{}")));
        providerMock.stubFor(post(urlPathEqualTo("/api/chat")).willReturn(aResponse()
                .withStatus(500).withBody("{}")));

        assertThat(chat(key, "m-p").getStatusCode().value()).isEqualTo(503);

        ArgumentCaptor<RoutingOutcome> failures = ArgumentCaptor.forClass(RoutingOutcome.class);
        verify(rewardReporter, atLeast(2)).reportFailure(failures.capture());
        List<String> penalizedArms = failures.getAllValues().stream()
                .map(RoutingOutcome::armId).toList();
        assertThat(penalizedArms)
                .as("every arm penalized at most once (distinct captures, REQ-S9-07)")
                .doesNotHaveDuplicates()
                .contains("openai:m-p");
    }

    private ResponseEntity<String> chat(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "rewards " + UUID.randomUUID()))), headers), String.class);
    }
}
