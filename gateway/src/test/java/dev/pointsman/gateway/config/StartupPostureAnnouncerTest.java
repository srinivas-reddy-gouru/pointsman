package dev.pointsman.gateway.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Each announcement is pinned INDIVIDUALLY: it fires when its setting is in the dev posture,
 * names its own property, and stays silent when the setting is production-safe. The announcer
 * is constructed directly (no context) because what needs pinning is which line fires for
 * which value - and the logger is the console logger, so what these tests capture is exactly
 * what {@code docker logs} shows.
 */
class StartupPostureAnnouncerTest {

    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

    @BeforeEach
    void captureLogs() {
        logger = (Logger) LoggerFactory.getLogger(StartupPostureAnnouncer.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    private static StartupPostureAnnouncer announcer(boolean debugSampleContent,
                                                     boolean allowRequestOverride,
                                                     boolean envPostEnabled,
                                                     boolean counterStoreEnabled,
                                                     String openaiKey, String anthropicKey,
                                                     boolean debugLoggingOn) {
        return new StartupPostureAnnouncer(debugSampleContent, allowRequestOverride,
                envPostEnabled, counterStoreEnabled, openaiKey, anthropicKey, debugLoggingOn);
    }

    private List<String> warns() {
        return appender.list.stream()
                .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    @DisplayName("the production-safe posture announces nothing - silence means safe, so it must be earned")
    void productionSafePostureIsSilent() {
        announcer(false, false, false, true, "sk-real-key-value", "sk-ant-real", false)
                .afterPropertiesSet();
        assertThat(warns()).isEmpty();
    }

    @Test
    @DisplayName("debug-sample-content on: announces durable customer content by property name")
    void debugSampleContentAnnounces() {
        announcer(true, false, false, true, "", "", false).afterPropertiesSet();
        assertThat(warns()).singleElement().asString()
                .contains("pointsman.cache.debug-sample-content")
                .contains("PROMPT AND RESPONSE TEXT");
    }

    @Test
    @DisplayName("request-override on: announces that callers can skip the safety chain")
    void allowRequestOverrideAnnounces() {
        announcer(false, true, false, true, "", "", false).afterPropertiesSet();
        assertThat(warns()).singleElement().asString()
                .contains("pointsman.guardrails.allow-request-override")
                .contains("X-Guardrails");
    }

    @Test
    @DisplayName("writable /actuator/env on: announces the management-surface exposure")
    void envPostAnnounces() {
        announcer(false, false, true, true, "", "", false).afterPropertiesSet();
        assertThat(warns()).singleElement().asString()
                .contains("management.endpoint.env.post.enabled")
                .contains("data-plane ingress");
    }

    @Test
    @DisplayName("counter store off: announces the single-instance posture and what it cannot do")
    void storeDisabledAnnounces() {
        announcer(false, false, false, false, "", "", false).afterPropertiesSet();
        assertThat(warns()).singleElement().asString()
                .contains("pointsman.redis.enabled=false")
                .contains("neither written nor enforced");
    }

    @Test
    @DisplayName("placeholder provider keys announce per provider; real-looking and absent keys stay silent")
    void placeholderKeysAnnounce() {
        announcer(false, false, false, true, "dummy-key", "changeme", false).afterPropertiesSet();
        assertThat(warns()).hasSize(2);
        assertThat(warns().get(0)).contains("OPENAI_API_KEY").contains("fail at call time");
        assertThat(warns().get(1)).contains("ANTHROPIC_API_KEY");

        appender.list.clear();
        announcer(false, false, false, true, "", "sk-ant-genuine", false).afterPropertiesSet();
        assertThat(warns()).as("absent is Spring AI's own loud refusal; genuine is silent").isEmpty();
    }

    @Test
    @DisplayName("debug logging on: announces the log-volume posture")
    void debugLoggingAnnounces() {
        announcer(false, false, false, true, "", "", true).afterPropertiesSet();
        assertThat(warns()).singleElement().asString()
                .contains("logging.level.dev.pointsman.gateway=INFO");
    }

    @Test
    @DisplayName("the shipped gateway log level is INFO")
    void shippedGatewayLogLevelIsInfo() throws Exception {
        var properties = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));

        assertThat(properties).hasSize(1);
        assertThat(properties.getFirst().getProperty("logging.level.dev.pointsman.gateway"))
                .isEqualTo("INFO");
    }

    @Test
    @DisplayName("database acquisition is bounded by a visible, overrideable timeout")
    void databaseConnectionTimeoutIsBoundedAndOverrideable() throws Exception {
        assertThat(hikari(Map.of()).getConnectionTimeout()).isEqualTo(2_000L);
        assertThat(hikari(Map.of("POINTSMAN_DATABASE_CONNECTION_TIMEOUT_MS", "875"))
                .getConnectionTimeout()).isEqualTo(875L);
    }

    @Test
    @DisplayName("a held database call is bounded by statement, socket and connect timeouts, each overrideable")
    void heldDatabaseCallsAreBoundedAndOverrideable() throws Exception {
        var defaults = hikari(Map.of()).getDataSourceProperties();
        assertThat(defaults.getProperty("options")).isEqualTo("-c statement_timeout=10000");
        assertThat(defaults.getProperty("socketTimeout")).isEqualTo("15");
        assertThat(defaults.getProperty("connectTimeout")).isEqualTo("5");
        assertThat(Integer.parseInt(defaults.getProperty("socketTimeout")) * 1_000)
                .as("the socket must outlast the statement, so a live server's cancel arrives first")
                .isGreaterThan(10_000);

        var overridden = hikari(Map.of(
                "POINTSMAN_DATABASE_STATEMENT_TIMEOUT_MS", "2500",
                "POINTSMAN_DATABASE_SOCKET_TIMEOUT_SECONDS", "4",
                "POINTSMAN_DATABASE_CONNECT_TIMEOUT_SECONDS", "2")).getDataSourceProperties();
        assertThat(overridden.getProperty("options")).isEqualTo("-c statement_timeout=2500");
        assertThat(overridden.getProperty("socketTimeout")).isEqualTo("4");
        assertThat(overridden.getProperty("connectTimeout")).isEqualTo("2");
    }

    @Test
    @DisplayName("Flyway migrates the same database through its own connection, outside the pool's timeouts")
    void flywayUsesItsOwnConnectionToTheSameDatabase() throws Exception {
        var env = environment(Map.of("POSTGRES_HOST", "db.internal", "POSTGRES_USER", "migrator"));
        assertThat(env.getProperty("spring.flyway.url"))
                .isEqualTo(env.getProperty("spring.datasource.url"))
                .contains("db.internal");
        assertThat(env.getProperty("spring.flyway.user")).isEqualTo("migrator");
        assertThat(env.getProperty("spring.flyway.password")).isEqualTo(env.getProperty("spring.datasource.password"));
    }

    private static StandardEnvironment environment(Map<String, Object> environment) throws Exception {
        var env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment));
        for (var source : new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"))) {
            env.getPropertySources().addLast(source);
        }
        return env;
    }

    private static HikariConfig hikari(Map<String, Object> environment) throws Exception {
        HikariConfig config = new HikariConfig();
        Binder.get(environment(environment)).bind("spring.datasource.hikari", Bindable.ofInstance(config));
        return config;
    }
}
