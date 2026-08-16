package dev.pointsman.gateway.ratelimit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The pin for the refusal: a configured limit that nothing enforces must stop the gateway rather
 * than sit on the admin surface pretending to be in force.
 *
 * <p>The check is exercised directly rather than through a context, because what needs pinning is
 * the check's own logic and its MESSAGE - that it names the setting an operator has to change.
 * Whether Spring only instantiates it when the store is disabled is the
 * {@code @ConditionalOnProperty} annotation's job, which is declaration rather than behaviour.
 */
class LimitEnforcementBootCheckTest {

    private static LimitEnforcementBootCheck checkWith(Consumer<RateLimitProperties> configure) {
        return checkWith(configure, new dev.pointsman.gateway.tenancy.AuthProperties(null, null));
    }

    private static LimitEnforcementBootCheck checkWith(Consumer<RateLimitProperties> configure,
                                                       dev.pointsman.gateway.tenancy.AuthProperties auth) {
        RateLimitProperties props = new RateLimitProperties();
        configure.accept(props);
        return new LimitEnforcementBootCheck(props, auth);
    }

    @Test
    @DisplayName("limits configured while the counter store is disabled: refuses, naming the setting and the limit")
    void refusesWhenLimitsConfiguredAndStoreDisabled() {
        assertThatThrownBy(() -> checkWith(p -> p.setGlobalRpm(100L)).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pointsman.redis.enabled")
                .hasMessageContaining("global-rpm=100")
                .hasMessageContaining("enforced by nothing");
    }

    @Test
    @DisplayName("default-key ceilings are config too: configured while the store is disabled, they refuse by name")
    void defaultKeyCeilingsAreCheckedLikeTheGlobals() {
        var auth = new dev.pointsman.gateway.tenancy.AuthProperties(null,
                new dev.pointsman.gateway.tenancy.AuthProperties.DefaultKey(
                        new java.math.BigDecimal("25"), null, null, null));
        assertThatThrownBy(() -> checkWith(p -> { }, auth).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pointsman.auth.default-key.budget-usd=25")
                .hasMessageContaining("pointsman.redis.enabled");
        var rpmAuth = new dev.pointsman.gateway.tenancy.AuthProperties(null,
                new dev.pointsman.gateway.tenancy.AuthProperties.DefaultKey(null, 600, null, null));
        assertThatThrownBy(() -> checkWith(p -> { }, rpmAuth).afterPropertiesSet())
                .hasMessageContaining("pointsman.auth.default-key.rate-limit-rpm=600");
        assertThatCode(() -> checkWith(p -> { },
                new dev.pointsman.gateway.tenancy.AuthProperties(null,
                        new dev.pointsman.gateway.tenancy.AuthProperties.DefaultKey(null, null, null, java.util.List.of())))
                .afterPropertiesSet())
                .as("an allow-list-only default key configures no counter ceiling")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("no limits configured: starts normally - the refusal fires only when something would be a lie")
    void startsWhenNoLimitsConfigured() {
        assertThatCode(() -> checkWith(p -> { }).afterPropertiesSet()).doesNotThrowAnyException();
        assertThatCode(() -> checkWith(p -> p.setGlobalRpm(0L)).afterPropertiesSet())
                .as("a zero ceiling is not a configured limit")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("every global dimension is checked, not just the first")
    void everyDimensionIsChecked() {
        Map<String, Consumer<RateLimitProperties>> dims = new LinkedHashMap<>();
        dims.put("global-tpm", p -> p.setGlobalTpm(5000L));
        dims.put("global-budget-micros", p -> p.setGlobalBudgetMicros(1_000_000L));
        dims.put("global-concurrency", p -> p.setGlobalConcurrency(8L));
        dims.forEach((name, configure) ->
                assertThatThrownBy(() -> checkWith(configure).afterPropertiesSet())
                        .as("dimension: " + name)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(name));
    }

    @Test
    @DisplayName("the check is wired to fire only when the store is disabled")
    void conditionalOnStoreDisabled() {
        var conditional = LimitEnforcementBootCheck.class.getAnnotation(
                org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertThat(conditional).isNotNull();
        assertThat(conditional.name()).containsExactly(LimitEnforcementBootCheck.SETTING);
        assertThat(conditional.havingValue()).isEqualTo("false");
    }
}
