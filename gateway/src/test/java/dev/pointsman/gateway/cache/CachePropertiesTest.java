package dev.pointsman.gateway.cache;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CachePropertiesTest {

    private static CacheProperties props(Map<String, Integer> modelTtlHours) {
        return new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "e", false)),
                modelTtlHours);
    }

    /** Binds pointsman.cache the way the application does, from one property source. */
    private static CacheProperties bind(org.springframework.core.env.PropertySource<?> source) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(source);
        return new Binder(ConfigurationPropertySources.get(env)).bindOrCreate("pointsman.cache", CacheProperties.class);
    }

    private static CacheProperties bindProperties(Map<String, Object> properties) {
        return bind(new MapPropertySource("test", properties));
    }

    @Test
    void perModelTtlOverridesBase() {
        var props = props(Map.of("gpt-4o", 1, "claude-haiku-4-5", 48));
        assertThat(props.l2TtlFor("gpt-4o")).isEqualTo(Duration.ofHours(1));
        assertThat(props.l2TtlFor("claude-haiku-4-5")).isEqualTo(Duration.ofHours(48));
    }

    @Test
    void unlistedOrNullModelFallsBackToBaseTtl() {
        var props = props(Map.of("gpt-4o", 1));
        assertThat(props.l2TtlFor("some-other-model")).isEqualTo(Duration.ofHours(24));
        assertThat(props.l2TtlFor(null)).isEqualTo(Duration.ofHours(24));
    }

    /**
     * Was {@code nonPositiveOverrideIsIgnored}: a 0 override silently fell back to the base TTL. An explicit
     * non-positive lifetime is an operator error, and v1 qualification Q01.02 requires invalid configuration
     * to fail clearly rather than run on a value nobody chose (24 September 2026).
     */
    @Test
    void nonPositiveOverrideIsRefused() {
        assertThatThrownBy(() -> props(Map.of("gpt-4o", 0)))
                .hasMessageContaining("pointsman.cache.model-ttl-hours");
        assertThatThrownBy(() -> props(Map.of("gpt-4o", -3)))
                .hasMessageContaining("pointsman.cache.model-ttl-hours");
    }

    @Test
    void absentMapDefaultsToEmptyAndBaseTtl() {
        var props = props(null); // compact constructor defaults to Map.of()
        assertThat(props.l2TtlFor("gpt-4o")).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void absentKeysKeepTheirDefaults() {
        CacheProperties p = bindProperties(Map.of("pointsman.cache.enabled", "true"));
        assertThat(p.l2().ttlHours()).isEqualTo(24);
        assertThat(p.l2().warnThreshold()).isEqualTo(0.85);
        assertThat(p.minPromptChars()).isEqualTo(20);
        assertThat(p.thresholdFor(Modality.TEXT)).isEqualTo(0.92);

        CacheProperties partial = bindProperties(Map.of("pointsman.cache.l2.warn-threshold", "0.9",
                "pointsman.cache.modalities.text.enabled", "true"));
        assertThat(partial.l2().ttlHours()).as("an absent ttl-hours beside a set sibling").isEqualTo(24);
        assertThat(partial.thresholdFor(Modality.TEXT)).as("an absent threshold beside a set sibling").isEqualTo(0.92);
    }

    @Test
    void validOverridesBind() {
        CacheProperties p = bindProperties(Map.of(
                "pointsman.cache.l2.ttl-hours", "1",
                "pointsman.cache.l2.warn-threshold", "0.5",
                "pointsman.cache.min-prompt-chars", "5",
                "pointsman.cache.modalities.text.enabled", "true",
                "pointsman.cache.modalities.text.threshold", "0.95",
                "pointsman.cache.model-ttl-hours.gpt-4o", "2"));
        assertThat(p.l2().ttlHours()).isEqualTo(1);
        assertThat(p.l2().warnThreshold()).isEqualTo(0.5);
        assertThat(p.minPromptChars()).isEqualTo(5);
        assertThat(p.thresholdFor(Modality.TEXT)).isEqualTo(0.95);
        assertThat(p.l2TtlFor("gpt-4o")).isEqualTo(Duration.ofHours(2));
    }

    /**
     * Q01.02: each explicit invalid value refuses binding - naming its property - instead of being replaced by
     * the default. Before 24 September 2026 every one of these started a gateway on 24 h, 0.85, 20 or 0.92.
     */
    @Test
    void explicitInvalidValuesAreRefused() {
        Map<String, String> invalid = new java.util.LinkedHashMap<>();
        invalid.put("pointsman.cache.l2.ttl-hours", "0");
        invalid.put("pointsman.cache.l2.warn-threshold", "1.5");
        invalid.put("pointsman.cache.min-prompt-chars", "-1");
        invalid.put("pointsman.cache.modalities.text.threshold", "1.5");
        invalid.put("pointsman.cache.model-ttl-hours.gpt-4o", "-2");
        invalid.forEach((key, value) -> {
            Map<String, Object> source = new HashMap<>();
            source.put(key, value);
            if (key.startsWith("pointsman.cache.modalities.")) source.put("pointsman.cache.modalities.text.enabled", "true");
            assertThatThrownBy(() -> bindProperties(source))
                    .as(key + "=" + value)
                    .isInstanceOf(BindException.class)
                    .satisfies(e -> assertThat(causes(e)).contains(key.substring(key.lastIndexOf('.') + 1)));
        });
        Map<String, Object> negativeTtl = Map.of("pointsman.cache.l2.ttl-hours", "-4");
        assertThatThrownBy(() -> bindProperties(negativeTtl)).isInstanceOf(BindException.class);
        Map<String, Object> zeroThreshold = Map.of("pointsman.cache.modalities.text.enabled", "true",
                "pointsman.cache.modalities.text.threshold", "0");
        assertThatThrownBy(() -> bindProperties(zeroThreshold)).isInstanceOf(BindException.class);
    }

    /**
     * The v1 release overlay's L2 TTL must actually reach the binding (v1 qualification Q01.02): a key that binds
     * nothing would leave the gateway silently on 24 h. Bound through a source named like the real one, because
     * Spring maps environment-variable names (TTLHOURS, and the legacy TTL_HOURS spelling) only for the
     * systemEnvironment source; checked 24 September 2026 that both spellings reach ttl-hours.
     */
    @Test
    void theV1ComposeOverlaySetsAOneHourL2Ttl() throws Exception {
        Map<String, Object> environment = gatewayEnvironmentOf(Path.of("..", "docker", "docker-compose.v1.yml"));
        CacheProperties p = bind(new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment));
        assertThat(p.l2().ttlHours()).as("pointsman.cache.l2.ttl-hours from the v1 overlay").isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> gatewayEnvironmentOf(Path compose) throws Exception {
        Map<String, Object> doc = new org.yaml.snakeyaml.Yaml().load(Files.readString(compose));
        Map<String, Object> services = (Map<String, Object>) doc.get("services");
        Map<String, Object> gateway = (Map<String, Object>) services.get("gateway");
        Map<String, Object> env = new HashMap<>();
        ((Map<String, Object>) gateway.get("environment")).forEach((k, v) -> env.put(k, String.valueOf(v)));
        return env;
    }

    private static String causes(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) sb.append(c.getMessage()).append(" | ");
        return sb.toString();
    }
}
