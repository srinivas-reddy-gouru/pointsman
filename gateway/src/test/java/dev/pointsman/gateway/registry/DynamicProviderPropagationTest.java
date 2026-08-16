package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.AuthRedis;
import dev.pointsman.gateway.proxy.DynamicChatModelCache;
import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProvider;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.registry.admin.RegistryVersionRepository;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * THE Phase 2 propagation proof — the PROVIDER edition of {@link RegistryPropagationTest}, with the
 * leak-watch ending: a provider-row change on instance A's path must (1) flip instance B's snapshot
 * with no restart and no TTL, and (2) make B's ChatModel cache CLOSE its now-stale client — the
 * jdkClient handle observably terminated — via the swap-listener → sweep chain. Config propagation
 * without connection-pool cleanup is exactly how a fleet accumulates orphaned pools, so the test
 * asserts the close, not just the config flip.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class DynamicProviderPropagationTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        r.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        r.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        r.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type", () -> "TIMESTAMP_WITH_TIMEZONE");
        r.add("spring.flyway.enabled", () -> "false");
    }

    @Autowired RegistryModelRepository models;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryVersionRepository versions;
    @Autowired PlatformTransactionManager txManager;
    @Autowired JdbcTemplate jdbc;

    private LettuceConnectionFactory redisFactory;
    private RedisMessageListenerContainer subscribers;
    private RegistryChangePublisher publisher;
    private TransactionTemplate tx;
    private final DynamicChatModelCache cacheOnB = new DynamicChatModelCache(new SimpleMeterRegistry());

    @BeforeEach
    void setUp() {
        jdbc.update("delete from registry_version");
        jdbc.update("insert into registry_version (id, version) values (1, 0)");
        redisFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        redisFactory.afterPropertiesSet();
        redisFactory.start();
        publisher = new RegistryChangePublisher(new AuthRedis(redisFactory));
        tx = new TransactionTemplate(txManager);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (subscribers != null) {
            subscribers.stop();
            subscribers.destroy();
        }
        redisFactory.destroy();
        cacheOnB.shutdown();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aProviderRowChangeOnAReachesBAndClosesItsStaleClient() throws Exception {
        // ── A row-backed vendor with one bound model, registry at version 1 ──
        tx.executeWithoutResult(s -> {
            RegistryProvider vendor = new RegistryProvider("rowvendor", "openai_compatible");
            vendor.setBaseUrl("http://127.0.0.1:9/v1");
            vendor.setCredentialRef("env:HOME");
            vendor.setEnabled(true);
            providerRepo.save(vendor);
            RegistryModel model = new RegistryModel(vendor.getId(), "rowvendor-large");
            model.setEnabled(true);   // a registry with zero enabled models holds the yaml seed
            models.save(model);
            versions.bump();
        });

        // Two "gateway processes". B carries the data-plane machinery under test: its ChatModel
        // cache sweeps on every snapshot swap, exactly as DynamicProviderFactory wires in prod.
        ModelRegistry registryA = new ModelRegistry(models, providerRepo, versions, seed(), new SimpleMeterRegistry());
        ModelRegistry registryB = new ModelRegistry(models, providerRepo, versions, seed(), new SimpleMeterRegistry());
        registryB.addSwapListener(() -> cacheOnB.sweep(registryB.snapshot()));
        registryA.initialLoad();
        registryB.initialLoad();

        assertThat(registryB.snapshot().providers().get("rowvendor").baseUrl())
                .isEqualTo("http://127.0.0.1:9/v1");

        // B has served traffic for this vendor: a live ChatModel with a live HTTP client.
        cacheOnB.chatModelFor(registryB.snapshot().providers().get("rowvendor"));
        DynamicChatModelCache.Entry staleToBe = cacheOnB.entryFor("rowvendor");
        assertThat(staleToBe.jdkClient().isTerminated()).isFalse();

        subscribers = new RedisMessageListenerContainer();
        subscribers.setConnectionFactory(redisFactory);
        subscribers.afterPropertiesSet();
        subscribers.start();
        ChannelTopic topic = new ChannelTopic(RegistryChangePublisher.CHANNEL);
        subscribers.addMessageListener((m, p) -> registryA.reload(), topic);
        subscribers.addMessageListener((m, p) -> registryB.reload(), topic);
        Thread.sleep(300);   // let the subscription establish before any publish

        // ── The operator moves the vendor (new base_url) on instance A's path ──
        tx.executeWithoutResult(s -> {
            RegistryProvider vendor = providerRepo.findByName("rowvendor").orElseThrow();
            vendor.setBaseUrl("https://api.rowvendor.example/v2");
            providerRepo.save(vendor);
            versions.bump();
            publisher.publishChanged(versions.currentVersion().orElseThrow());
        });

        // (1) B's snapshot flips — pushed, not restarted, no TTL to wait out.
        await().atMost(java.time.Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(registryB.snapshot().providers().get("rowvendor").baseUrl())
                        .isEqualTo("https://api.rowvendor.example/v2"));

        // (2) THE LEAK-WATCH ASSERTION: B's swap listener swept the changed provider — the stale
        // entry is gone AND its HTTP client is terminally closed, not dereferenced-for-GC. The
        // next request builds a fresh client against the new base_url.
        await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(cacheOnB.entryFor("rowvendor")).isNull();
            assertThat(staleToBe.jdkClient().isTerminated()).isTrue();
        });

        // And the fresh build serves the NEW config on B.
        cacheOnB.chatModelFor(registryB.snapshot().providers().get("rowvendor"));
        assertThat(cacheOnB.entryFor("rowvendor")).isNotSameAs(staleToBe);

        // Version convergence across the fleet.
        assertThat(registryA.snapshot().version()).isEqualTo(registryB.snapshot().version()).isEqualTo(2L);
    }

    private static RegistrySeed seed() {
        return new RegistrySeed(new CatalogProperties(Map.of()), new PricingProperties(Map.of()),
                new ModelAliasProperties(Map.of()),
                new RoutingProperties(List.of(), "openai", Map.of(), null, null, null, false, Map.of()),
                new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2"));
    }
}
