package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.ratelimit.RateLimitProperties;
import dev.pointsman.gateway.ratelimit.PlatformCeilingRules;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** R1: actual endpoint, isolated H2 and no Redis/provider/refresh call. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=platform-ceiling-readout")
@ActiveProfiles("test")
class PlatformCeilingReadoutApiTest {
    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired RateLimitProperties properties;
    // Supply only a read fixture after legal, unlimited startup. No boot guard is bypassed,
    // no counter store is started, and this test makes no request-enforcement claim.
    @MockitoBean PlatformCeilingRules ruleFixture;
    @Autowired ConfigurableEnvironment environment;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwords;

    @Test
    void constructedRulesRemainTheReadoutWhileConcurrencyTracksItsOwnMutableHolder() {
        accounts.save(new AdminAccount("readout-admin", passwords.encode("synthetic"), Role.ADMIN));
        Long originalRpm = properties.getGlobalRpm(), originalTpm = properties.getGlobalTpm();
        Long originalSpend = properties.getGlobalBudgetMicros(), originalConcurrency = properties.getGlobalConcurrency();
        long originalRpmWindow = properties.getRpmWindowMillis(), originalTpmWindow = properties.getTpmWindowMillis();
        long originalBudgetWindow = properties.getBudgetWindowMillis();
        try {
            properties.setGlobalRpm(100L); properties.setGlobalTpm(0L);
            properties.setGlobalBudgetMicros(12345678L); properties.setGlobalConcurrency(7L);
            properties.setBudgetWindowMillis(86400000L);
            var captured = new PlatformCeilingRules(properties);
            when(ruleFixture.rules()).thenReturn(captured.rules());
            assertThat(((Number) read().get("pointsman.ratelimit.global-rpm").get("value")).longValue()).isEqualTo(100L);
            // Simulate the lifecycle mismatch after the real snapshot was constructed.
            // Mutate source provenance too: the old YAML provenance cannot describe the loaded rules.
            environment.getPropertySources().addFirst(new MapPropertySource("manager", Map.of(
                    "pointsman.ratelimit.global-rpm", 50,
                    "pointsman.ratelimit.global-tpm", 9000,
                    "pointsman.ratelimit.global-budget-micros", 98765432)));
            properties.setGlobalRpm(50L);
            properties.setGlobalTpm(9000L);
            properties.setGlobalBudgetMicros(98765432L);
            properties.setGlobalConcurrency(3L);
            properties.setRpmWindowMillis(1234L);
            properties.setTpmWindowMillis(5678L);
            properties.setBudgetWindowMillis(3600000L);
            assertLoaded(read(), 3);

            properties.setGlobalRpm(null);
            properties.setGlobalTpm(-1L);
            properties.setGlobalBudgetMicros(0L);
            properties.setGlobalConcurrency(0L);
            assertLoaded(read(), 0);
        } finally {
            environment.getPropertySources().remove("manager");
            properties.setGlobalRpm(originalRpm); properties.setGlobalTpm(originalTpm);
            properties.setGlobalBudgetMicros(originalSpend); properties.setGlobalConcurrency(originalConcurrency);
            properties.setRpmWindowMillis(originalRpmWindow); properties.setTpmWindowMillis(originalTpmWindow);
            properties.setBudgetWindowMillis(originalBudgetWindow);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> read() {
        var response = rest.withBasicAuth("readout-admin", "synthetic")
                .getForEntity("http://localhost:" + port + "/admin/control/effective", Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        var result = new java.util.HashMap<String, Map<String, Object>>();
        for (var row : (List<Map<String, Object>>) response.getBody().get("budgets")) {
            result.put((String) row.get("key"), row);
        }
        return result;
    }

    private static void assertLoaded(Map<String, Map<String, Object>> rows, int concurrency) {
        var rpm = rows.get("pointsman.ratelimit.global-rpm");
        var tpm = rows.get("pointsman.ratelimit.global-tpm");
        var spend = rows.get("pointsman.ratelimit.global-budget-micros");
        assertThat(((Number) rpm.get("value")).longValue()).isEqualTo(100L);
        assertThat(tpm.get("value")).as("zero at construction synthesized no rule; later positive target cannot add one").isNull();
        assertThat(((Number) spend.get("value")).longValue()).as("exact USD-to-micros projection of the loaded rule").isEqualTo(12345678L);
        for (var row : List.of(rpm, tpm, spend)) {
            assertThat(row).containsEntry("source", "runtime-holder").containsEntry("mutability", "boot");
            assertThat((String) row.get("description")).contains("shared across organizations", "restart required");
        }
        assertThat((String) rpm.get("description")).contains("rolling 1 minute");
        assertThat((String) spend.get("description")).contains("calendar 1 day", "00:00", "UTC", "micro-dollars");
        var conc = rows.get("pointsman.ratelimit.global-concurrency");
        assertThat(((Number) conc.get("value")).longValue()).isEqualTo(concurrency);
        assertThat(conc).containsEntry("mutability", "refreshable");
        assertThat(conc.get("source")).isNotEqualTo("runtime-holder");
    }
}
