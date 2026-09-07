package dev.pointsman.gateway.ratelimit;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.core.limit.LimitCounter;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.redis.RedisScriptExecutor;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The engine's failure-posture pin: an engine that throws on EVERY call, installed @Primary on
 * the real request path, yields NO verdict - rate limits fail OPEN (the request succeeds), the
 * failure lands on the error counter, and nothing propagates. Since the rules decide alone, this
 * is the degraded-store contract, not a shadow licence. Remove the try/catch in {@code attempt}
 * and this class reddens.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=limit-counting-broken")
@ActiveProfiles("test")
class LimitCountingNeverAffectsRequestTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @TestConfiguration
    static class BrokenCounting {
        @Bean
        @Primary
        LimitRuleEngine brokenRuleEngine(LimitRuleSnapshot snapshot, RateLimitProperties props,
                                                 ObjectProvider<RateLimitStrategyRegistry> strategies,
                                                 ObjectProvider<RedisScriptExecutor> redis,
                                                 MeterRegistry meters, java.time.Clock clock,
                                                 PlatformCeilingRules platformCeiling,
                                                 DefaultKeyCeilingRules defaultKeyCeiling) {
            return new LimitRuleEngine(snapshot, props, strategies, redis, meters, clock,
                    platformCeiling, defaultKeyCeiling) {
                @Override protected List<LimitCounter> resolveFor(
                        dev.pointsman.gateway.core.limit.RequestEndpoint endpoint, IdentityBundle bundle,
                        ScopePath path, String resolvedModel, String sessionId) {
                    throw new IllegalStateException("deliberately broken counting");
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;

    private String key;

    @BeforeEach
    void setUp() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"reply"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-count").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().orgInherit().key("m-count").issue(admin);
    }

    @Test
    @DisplayName("counting that throws on every call changes NOTHING - the request succeeds")
    void brokenCountingChangesNothing() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        ResponseEntity<String> res = rest.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-count",
                        "messages", List.of(Map.of("role", "user", "content", "hello"))), headers),
                String.class);

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getBody()).contains("reply");
    }
}
