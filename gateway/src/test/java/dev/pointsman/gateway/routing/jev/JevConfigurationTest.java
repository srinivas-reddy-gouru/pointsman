package dev.pointsman.gateway.routing.jev;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.*;

class JevConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(JevConfiguration.class)
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);
    @Test void defaultOffCreatesNoNetworkClientOrStrategy() {
        context.run(c -> { assertThat(c).hasNotFailed();assertThat(c).doesNotHaveBean(JevTransport.class).doesNotHaveBean(JevStrategy.class); });
    }
    @Test void enabledWithoutExplicitOptInsFailsStartup() {
        context.withPropertyValues("pointsman.jev.enabled=true").run(c -> assertThat(c).hasFailed());
    }
    @Test void explicitOptInsBindAndWireStrategyWithoutMakingNetworkCall() {
        context.withPropertyValues("pointsman.jev.enabled=true", "pointsman.jev.api-key=test-secret",
                "pointsman.jev.allowed-tenants[0]=tenant-a", "pointsman.jev.task-models.code[0]=coder")
                .run(c -> { assertThat(c).hasNotFailed().hasSingleBean(JevStrategy.class).hasSingleBean(JevTransport.class);
                    assertThat(c.getBean(JevProperties.class).taskModels().get("code")).containsExactly("coder"); });
    }
    private ApplicationContextRunner shippedYaml() {
        return context.withInitializer(c -> {
            try {
                for (var source : new org.springframework.boot.env.YamlPropertySourceLoader().load(
                        "shipped-routing", new org.springframework.core.io.ClassPathResource("routing.yml"))) {
                    c.getEnvironment().getPropertySources().addLast(source);
                }
            } catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
        });
    }

    @Test void shippedYamlBindsStrictlyWithoutOverlappingRoutingNamespace() {
        shippedYaml().withPropertyValues("POINTSMAN_JEV_ENABLED=false").run(c -> {
            assertThat(c).hasNotFailed().doesNotHaveBean(JevTransport.class);
            assertThat(c.getEnvironment().getProperty("pointsman.routing.jev.enabled")).isNull();
            var p = org.springframework.boot.context.properties.bind.Binder.get(c.getEnvironment()).bind(
                    "pointsman.jev", org.springframework.boot.context.properties.bind.Bindable.of(JevProperties.class),
                    new org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler(
                            org.springframework.boot.context.properties.bind.BindHandler.DEFAULT)).get();
            assertThat(p.enabled()).isFalse();
            assertThat(p.model()).isEqualTo("jev-1.13.0");
            assertThat(p.allowedTenants()).isEmpty();
            assertThat(p.taskModels()).isEmpty();
        });
    }

    @Test void shippedEnvironmentPlaceholdersReachEnabledBeanWithAllOverrides() {
        shippedYaml().withPropertyValues(
                "POINTSMAN_JEV_ENABLED=true", "POINTSMAN_JEV_ENDPOINT=https://jev-test.invalid/v1/systemone",
                "POINTSMAN_JEV_MODEL=jev-1.13.0", "POINTSMAN_JEV_API_KEY=fake-key-not-sent",
                "POINTSMAN_JEV_TIMEOUT_MS=400", "POINTSMAN_JEV_CONNECT_TIMEOUT_MS=100",
                "POINTSMAN_JEV_MAX_CONCURRENT=2", "POINTSMAN_JEV_REQUESTS_PER_MINUTE=60",
                "POINTSMAN_JEV_MAX_CALLS_PER_PROCESS=500", "POINTSMAN_JEV_BREAKER_FAILURES=3",
                "POINTSMAN_JEV_BREAKER_OPEN_MS=555", "POINTSMAN_JEV_MAX_INPUT_CHARACTERS=456",
                "POINTSMAN_JEV_MAX_MESSAGES=7", "POINTSMAN_JEV_MAX_REQUEST_BYTES=8192",
                "POINTSMAN_JEV_MAX_RESPONSE_BYTES=4096", "POINTSMAN_JEV_MINIMUM_CONFIDENCE=0.6",
                "POINTSMAN_JEV_PROBABILITY_TOLERANCE=0.000002", "POINTSMAN_JEV_ALLOWED_TENANTS=alpha,beta",
                "pointsman.jev.task-models.code[0]=coder").run(c -> {
                    assertThat(c).hasNotFailed().hasSingleBean(JevStrategy.class).hasSingleBean(JevTransport.class);
                    assertThat(c.getBean(JevProperties.class)).isEqualTo(new JevProperties(true,
                            java.net.URI.create("https://jev-test.invalid/v1/systemone"), "jev-1.13.0", "fake-key-not-sent",
                            400, 100, 2, 60, 500, 3, 555, 456, 7, 8192, 4096, .6, .000002,
                            java.util.Set.of("alpha", "beta"), java.util.Map.of("code", java.util.List.of("coder"))));
                });
    }

}
