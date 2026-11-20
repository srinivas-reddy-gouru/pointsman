package dev.pointsman.gateway.cache;

import com.github.benmanes.caffeine.cache.Cache;
import dev.pointsman.gateway.api.dto.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

class L1WeightConfigurationTest {
    private CacheProperties bind(Map<String, Object> values) {
        var env = new StandardEnvironment();
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, values));
        return Binder.get(env).bindOrCreate("pointsman.cache", CacheProperties.class);
    }

    @Test void realEnvironmentSpellingBindsEveryWeightControlAndKeepsPartialDefaults() {
        var p = bind(Map.of("POINTSMAN_CACHE_L1_MAXWEIGHTBYTES", "100000000",
                "POINTSMAN_CACHE_L1_MINENTRYWEIGHTBYTES", "5000", "POINTSMAN_CACHE_L1_ENTRYOVERHEADBYTES", "1200"));
        assertThat(p.l1().maxWeightBytes()).isEqualTo(100000000);
        assertThat(p.l1().minEntryWeightBytes()).isEqualTo(5000);
        assertThat(p.l1().entryOverheadBytes()).isEqualTo(1200);
        assertThat(p.l1().maxSize()).isEqualTo(10000);
        assertThat(p.l1().effectiveMaxWeightBytes()).isEqualTo(50000000);
        assertThat(p.l1().ttlMinutes()).isEqualTo(15);
    }

    @Test void changedBudgetChangesRetentionAndCountsLargeKeys() {
        var response = new ChatCompletionResponse("id", "chat.completion", 0, "m",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "x".repeat(1000)), "stop")), null);
        var small = new ExactMatchCache(props(new CacheProperties.L1(10, 15, 1000, 100, 0)), true);
        small.put("key", response);
        ((Cache<?, ?>) ReflectionTestUtils.getField(small, "cache")).cleanUp();
        assertThat(small.get("key")).isNull();
        var large = new ExactMatchCache(props(new CacheProperties.L1(100, 15, 10000, 100, 0)), true);
        large.put("key", response);
        assertThat(large.get("key")).isEqualTo(response);
        large.put("k".repeat(6000), response);
        ((Cache<?, ?>) ReflectionTestUtils.getField(large, "cache")).cleanUp();
        assertThat(large.get("k".repeat(6000))).isNull();
    }

    private CacheProperties props(CacheProperties.L1 l1) {
        return new CacheProperties(true, "exact", "v1", 20, false, l1, null, null, null);
    }

    @Test void adminProvenanceRecognisesTheSameRealEnvironmentSpelling() {
        var env = new StandardEnvironment();
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("POINTSMAN_CACHE_L1_MAXWEIGHTBYTES", "100000000")));
        var service = org.mockito.Mockito.mock(dev.pointsman.gateway.api.admin.ControlEffectiveService.class,
                org.mockito.Mockito.CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "env", env);
        assertThat((String) ReflectionTestUtils.invokeMethod(service, "sourceOf", "pointsman.cache.l1.max-weight-bytes"))
                .isEqualTo("env-override");
        assertThat((String) ReflectionTestUtils.invokeMethod(service, "sourceOf", "pointsman.cache.l1.entry-overhead-bytes"))
                .isEqualTo("default");
    }

    @Test void invalidValuesRefuseRatherThanSilentlyRestoreDefaults() {
        for (String key : List.of("MAXSIZE", "TTLMINUTES", "MAXWEIGHTBYTES", "MINENTRYWEIGHTBYTES")) {
            assertThatThrownBy(() -> bind(Map.of("POINTSMAN_CACHE_L1_" + key, "0")))
                    .as(key).hasRootCauseInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> bind(Map.of("POINTSMAN_CACHE_L1_ENTRYOVERHEADBYTES", "-1")))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bind(Map.of("POINTSMAN_CACHE_L1_MAXWEIGHTBYTES", "10")))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }
}
