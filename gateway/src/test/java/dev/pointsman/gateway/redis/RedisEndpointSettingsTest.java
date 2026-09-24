package dev.pointsman.gateway.redis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * v1 qualification Q01.02 (24 September 2026): an endpoint's explicit out-of-range port or command deadline refuses
 * binding instead of silently becoming 6379 / 250 ms. The counter store's deadline decides when a budgeted request is
 * refused as unverifiable, so a mistyped value running as a default nobody chose is exactly the failure to prevent.
 */
class RedisEndpointSettingsTest {

    private static RedisProperties.Node bindCounter(Map<String, Object> properties) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return new Binder(ConfigurationPropertySources.get(env))
                .bindOrCreate("pointsman.redis.counter", RedisProperties.Node.class);
    }

    private static String causes(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) sb.append(c.getMessage()).append(" | ");
        return sb.toString();
    }

    @Test
    @DisplayName("absent port and deadline take their defaults")
    void absentValuesDefault() {
        RedisProperties.Node node = bindCounter(Map.of("pointsman.redis.counter.host", "redis-counter"));
        assertThat(node.port()).isEqualTo(6379);
        assertThat(node.commandTimeoutMs()).isEqualTo(250);
    }

    @Test
    @DisplayName("valid explicit values bind unchanged")
    void validValuesBind() {
        RedisProperties.Node node = bindCounter(Map.of(
                "pointsman.redis.counter.port", "6380",
                "pointsman.redis.counter.command-timeout-ms", "400"));
        assertThat(node.port()).isEqualTo(6380);
        assertThat(node.commandTimeoutMs()).isEqualTo(400);
    }

    @Test
    @DisplayName("a zero or negative command deadline is refused by name")
    void nonPositiveDeadlineRefused() {
        for (String value : new String[] {"0", "-5"}) {
            Map<String, Object> source = new HashMap<>(Map.of("pointsman.redis.counter.command-timeout-ms", value));
            assertThatThrownBy(() -> bindCounter(source)).as(value)
                    .isInstanceOf(BindException.class)
                    .satisfies(e -> assertThat(causes(e)).contains("command-timeout-ms"));
        }
    }

    @Test
    @DisplayName("a standalone port outside 1-65535 is refused; cluster mode ignores host and port")
    void portRange() {
        for (String value : new String[] {"0", "-1", "70000"}) {
            Map<String, Object> source = new HashMap<>(Map.of("pointsman.redis.counter.port", value));
            assertThatThrownBy(() -> bindCounter(source)).as(value)
                    .isInstanceOf(BindException.class)
                    .satisfies(e -> assertThat(causes(e)).contains("port"));
        }
        RedisProperties.Node cluster = new RedisProperties.Node("ignored", 0, "", 2000, "cluster", "a:6379,b:6379");
        assertThat(cluster.isCluster()).isTrue();
    }
}
