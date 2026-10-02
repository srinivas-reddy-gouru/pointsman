package dev.pointsman.gateway.quality;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AQ43: every quality knob binds from YAML-style keys AND from environment variables (the deployment profile's
 * spelling), the defaults are the documented ones, and an out-of-bounds or incomplete value refuses BY NAME.
 * Bound with Spring's real Binder - the same machinery the application context uses - not by calling the
 * constructor, so a key that only binds from one source would be caught here.
 */
class QualityPropertiesBindingTest {

    static QualityProperties bindYaml(Map<String, Object> props) {
        return new Binder(new MapConfigurationPropertySource(props)).bindOrCreate("pointsman.quality", QualityProperties.class);
    }

    static QualityProperties bindEnv(Map<String, Object> env) {
        // The environment's OWN source name: Spring Boot applies its environment-variable mapper only to a source
        // named "systemEnvironment" (checker defect 2 bound under another name and proved nothing about env vars).
        StandardEnvironment e = new StandardEnvironment();
        e.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env));
        Iterable<ConfigurationPropertySource> sources = ConfigurationPropertySources.get(e);
        return new Binder(sources).bindOrCreate("pointsman.quality", QualityProperties.class);
    }

    @Test
    void theDefaultsAreOffAndDocumented() {
        QualityProperties p = bindYaml(Map.of());
        assertThat(p.enabled()).isFalse();
        assertThat(p.snapshotRefreshMs()).isEqualTo(10_000);
        assertThat(p.receiptTtlHours()).isEqualTo(168);
        assertThat(p.submissionsPerMinute()).isEqualTo(60);
        assertThat(p.audit().enabled()).isFalse();
        assertThat(p.audit().sampleRate()).isZero();
        assertThat(p.aux().enabled()).isFalse();
        assertThat(p.judge().enabled()).isFalse();
        assertThat(p.judge().payloadConsent()).isFalse();
        assertThat(p.observation().decisionOnly()).isFalse();
        assertThat(p.observation().alternativeAnswers()).isFalse();
        assertThat(p.cascade().enabled()).isFalse();
        assertThat(p.cascade().maxEscalations()).isEqualTo(1);
        assertThat(p).isEqualTo(QualityProperties.defaults());
    }

    @Test
    void yamlAndEnvironmentBindTheSameValues() {
        QualityProperties yaml = bindYaml(Map.of(
                "pointsman.quality.enabled", "true",
                "pointsman.quality.snapshot-refresh-ms", "5000",
                "pointsman.quality.receipt-ttl-hours", "48",
                "pointsman.quality.audit.sample-rate", "0.05",
                "pointsman.quality.aux.enabled", "true",
                "pointsman.quality.aux.account-id", "ops-eval",
                "pointsman.quality.aux.max-calls", "100",
                "pointsman.quality.aux.max-spend-micros", "5000000",
                "pointsman.quality.aux.max-concurrent", "2",
                "pointsman.quality.aux.reservation-micros", "20000"));
        QualityProperties env = bindEnv(Map.of(
                "POINTSMAN_QUALITY_ENABLED", "true",
                "POINTSMAN_QUALITY_SNAPSHOT_REFRESH_MS", "5000",
                "POINTSMAN_QUALITY_RECEIPT_TTL_HOURS", "48",
                "POINTSMAN_QUALITY_AUDIT_SAMPLE_RATE", "0.05",
                "POINTSMAN_QUALITY_AUX_ENABLED", "true",
                "POINTSMAN_QUALITY_AUX_ACCOUNT_ID", "ops-eval",
                "POINTSMAN_QUALITY_AUX_MAX_CALLS", "100",
                "POINTSMAN_QUALITY_AUX_MAX_SPEND_MICROS", "5000000",
                "POINTSMAN_QUALITY_AUX_MAX_CONCURRENT", "2",
                "POINTSMAN_QUALITY_AUX_RESERVATION_MICROS", "20000"));
        assertThat(env).isEqualTo(yaml);
        assertThat(yaml.aux().accountId()).isEqualTo("ops-eval");
        assertThat(env.snapshotRefreshMs()).isEqualTo(5000);   // not the default: the env value really bound
        // Spring's collapsed spelling binds too; the repository documents the underscore one.
        assertThat(bindEnv(Map.of("POINTSMAN_QUALITY_RECEIPTTTLHOURS", "12")).receiptTtlHours()).isEqualTo(12);
    }

    @Test
    void outOfBoundsValuesRefuseByName() {
        assertThatThrownBy(() -> bindYaml(Map.of("pointsman.quality.snapshot-refresh-ms", "10")))
                .isInstanceOf(BindException.class).rootCause().hasMessageContaining("snapshot-refresh-ms");
        assertThatThrownBy(() -> bindYaml(Map.of("pointsman.quality.audit.sample-rate", "1.5")))
                .isInstanceOf(BindException.class).rootCause().hasMessageContaining("sample-rate");
        assertThatThrownBy(() -> bindYaml(Map.of("pointsman.quality.cascade.max-escalations", "2")))
                .isInstanceOf(BindException.class).rootCause().hasMessageContaining("max-escalations");
        assertThatThrownBy(() -> bindYaml(Map.of("pointsman.quality.observation.alternative-rate", "0.5")))
                .isInstanceOf(BindException.class).rootCause().hasMessageContaining("alternative-rate");
    }

    @Test
    void enablingPaidPartsWithoutExplicitLimitsRefuses() {
        assertThatThrownBy(() -> bindYaml(Map.of("pointsman.quality.aux.enabled", "true")))
                .isInstanceOf(BindException.class).rootCause().hasMessageContaining("account-id");
        assertThatThrownBy(() -> bindYaml(Map.of("pointsman.quality.aux.enabled", "true",
                "pointsman.quality.aux.account-id", "ops")))
                .isInstanceOf(BindException.class).rootCause().hasMessageContaining("no implicit limits");
        assertThatThrownBy(() -> bindYaml(Map.of("pointsman.quality.judge.enabled", "true")))
                .isInstanceOf(BindException.class).rootCause().hasMessageContaining("no default judge");
    }

    @Test
    void anUnusedSourceTypeIsNotSilentlyAccepted() {
        // A map property source with the relaxed env spelling is NOT the environment; it must not bind as if it were.
        StandardEnvironment e = new StandardEnvironment();
        e.getPropertySources().addFirst(new MapPropertySource("not-env", Map.of("POINTSMAN_QUALITY_ENABLED", "true")));
        QualityProperties p = new Binder(ConfigurationPropertySources.get(e)).bindOrCreate("pointsman.quality", QualityProperties.class);
        assertThat(p.enabled()).isFalse();
    }
}
