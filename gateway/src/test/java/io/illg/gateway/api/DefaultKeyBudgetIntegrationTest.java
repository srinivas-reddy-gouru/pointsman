package io.illg.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.illg.gateway.tenancy.UsageEvent;
import io.illg.gateway.tenancy.UsageEventRepository;
import io.illg.gateway.tenancy.VirtualKeyPrincipal;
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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the no-auth default key's own budget enforces: with {@code require-virtual-key=false} and a
 * {@code default-key.budget-usd}, a keyless request is blocked 402 once that budget is reached — the
 * "configure the default key like any key" experience.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "illg.auth.default-key.budget-usd=0.01")
@ActiveProfiles("test")
class DefaultKeyBudgetIntegrationTest {

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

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
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("{}")));
    }

    @Test
    void defaultKeyBudgetBlocksKeylessRequestWith402() {
        // Spend already recorded under the default key exceeds its $0.01 budget.
        usageEvents.save(new UsageEvent(VirtualKeyPrincipal.ANON_TENANT_ID, VirtualKeyPrincipal.ANON_KEY_ID,
                "gpt-4o-mini", "openai", 1000, 1000, 2000, new BigDecimal("0.02"), false));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);     // no Authorization header — anonymous
        Map<String, Object> body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "hello there how are you")),
                "stream", false);

        var response = rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        provider.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }
}
