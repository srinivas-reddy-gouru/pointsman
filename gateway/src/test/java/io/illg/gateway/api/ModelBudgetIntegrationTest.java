package io.illg.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.illg.gateway.tenancy.UsageEvent;
import io.illg.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves a <b>per-model budget works without auth</b>: with {@code require-virtual-key=false} (the test
 * profile) an anonymous request is still blocked with 402 once the model's configured budget is reached.
 * This is the identity-free budget path — no key, no tenant, just a cap on a model.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "illg.budgets.models.gpt-4o-mini.amount-usd=0.01")
@ActiveProfiles("test")
class ModelBudgetIntegrationTest {

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    @LocalServerPort
    int port;
    @Autowired
    TestRestTemplate rest;
    @Autowired
    UsageEventRepository usageEvents;

    @BeforeEach
    void seed() {
        usageEvents.deleteAll();
        provider.resetAll();
        provider.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-4o-mini\","
                                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                                + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":1,"
                                + "\"total_tokens\":6}}")));
    }

    @Test
    void perModelBudgetBlocksAnonymousRequestWith402() {
        // Pre-existing spend on the model already exceeds its $0.01 cap (attributed to nobody in particular).
        usageEvents.save(new UsageEvent(UUID.randomUUID(), UUID.randomUUID(), "gpt-4o-mini", "openai",
                1000, 1000, 2000, new BigDecimal("0.02"), false));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);   // no Authorization header — anonymous
        Map<String, Object> body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "hello there how are you")),
                "stream", false);

        var response = rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        // Blocked before routing — the provider is never called.
        provider.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }
}
