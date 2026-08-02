package io.illg.gateway.ratelimit;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.illg.gateway.core.scope.ScopePath;
import io.illg.gateway.core.store.LimitRuleSnapshot;
import io.illg.gateway.identity.IdentityAdminService;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.registry.ModelRegistry;
import io.illg.gateway.registry.admin.RegistryModelRepository;
import io.illg.gateway.registry.admin.RegistryProviderRepository;
import io.illg.gateway.routing.PipelineFixtures.RegistryFixture;
import io.illg.gateway.routing.PipelineFixtures.ScopeChainFixture;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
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
 * THE LOAD-BEARING PIN, the ShadowNeverAffectsRequestTest idiom applied to the limits shadow: a
 * comparison that throws on EVERY call changes nothing. This context installs a deliberately
 * broken shadow (@Primary, throws before comparing anything) on the REAL request path; requests
 * succeed exactly as they would have, and every failure lands on the error counter. Remove the
 * try/catch in {@code observe} and this class reddens - that catch is the licence for unproven
 * code on the request path.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "illg.test.context-fork=limits-shadow-broken")
@ActiveProfiles("test")
class LimitShadowNeverAffectsRequestTest {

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
    static class BrokenShadow {
        @Bean
        @Primary
        LimitRuleShadow brokenLimitShadow(LimitRuleSnapshot snapshot, RateLimitProperties props,
                                          MeterRegistry meters) {
            return new LimitRuleShadow(snapshot, props, meters, new PlatformCeilingRules(props)) {
                @Override protected String compare(IdentityBundle bundle, ScopePath path) {
                    throw new IllegalStateException("deliberately broken limits comparison");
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
    @Autowired MeterRegistry meters;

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
        RegistryFixture.registry().model("m-shadow").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().orgInherit().key("m-shadow").issue(admin);
    }

    @Test
    @DisplayName("a shadow that throws on every call changes NOTHING - requests succeed, failures are counted")
    void brokenShadowChangesNothing() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        ResponseEntity<String> res = rest.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-shadow",
                        "messages", List.of(Map.of("role", "user", "content", "hello"))), headers),
                String.class);

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getBody()).contains("reply");

        var errors = meters.find(LimitRuleShadow.COUNTER).tag("outcome", "error").counter();
        assertThat(errors).isNotNull();
        assertThat(errors.count()).as("the failure is COUNTED, never propagated").isGreaterThan(0);
    }
}
