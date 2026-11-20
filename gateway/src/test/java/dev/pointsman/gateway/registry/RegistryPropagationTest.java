package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.AuthRedis;
import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE proof registry Phase 1 exists for: a control-plane write on one path reaches the data plane on
 * ALL instances with zero restart and no TTL wait. Instance A and instance B are two
 * {@link ModelRegistry} objects over the same Postgres (exactly what two gateway processes are), each
 * subscribed to {@code registry.changed}; a committed price change + publish must flip B's
 * {@code snapshot()} within pub/sub latency. The snapshot has NO TTL at all — push is the only
 * refresh — so an observed flip can only be propagation.
 *
 * <p>Also proves the after-commit discipline: a rolled-back registry write publishes nothing and
 * changes no instance's snapshot.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class RegistryPropagationTest {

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
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        r.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        r.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type", () -> "TIMESTAMP_WITH_TIMEZONE");
        r.add("spring.flyway.enabled", () -> "true");
    }

    @Autowired RegistryModelRepository models;
    @Autowired dev.pointsman.gateway.registry.admin.RegistryProviderRepository providerRepo;
    @Autowired RegistryVersionRepository versions;
    @Autowired PlatformTransactionManager txManager;
    @Autowired JdbcTemplate jdbc;

    private LettuceConnectionFactory redisFactory;
    private RedisMessageListenerContainer subscribers;
    private RegistryChangePublisher publisher;
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() throws Exception {
        // create-drop has no Flyway, so seed the single-row version counter V6 normally provides.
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
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aCommittedPriceChangeReachesEveryInstanceAndARolledBackOnePublishesNothing() throws Exception {
        // ── The registry starts serving: one enabled, priced model at version 1 ──
        tx.executeWithoutResult(s -> {
            // On the migrated schema V7 already seeded the three code providers, and inserting a
            // second "openai" is a unique violation - which is what this class did for as long as
            // it ran on an entity-generated schema that had no seed rows and no unique constraint
            // to notice. Found when the class was moved onto the migrations (2026-09-04).
            var openai = providerRepo.findByName("openai").orElseGet(() -> providerRepo.save(
                    new dev.pointsman.gateway.registry.admin.RegistryProvider("openai", "openai")));
            RegistryModel row = new RegistryModel(openai.getId(), "gpt-live");
            row.setInputPer1k(new BigDecimal("0.000150"));
            row.setOutputPer1k(new BigDecimal("0.000600"));
            row.setEnabled(true);
            models.save(row);
            versions.bump();
        });

        // Two "gateway processes": own snapshot references, same Postgres, both subscribed.
        ModelRegistry registryA = new ModelRegistry(models, providerRepo, versions, yamlSeed(), new SimpleMeterRegistry());
        ModelRegistry registryB = new ModelRegistry(models, providerRepo, versions, yamlSeed(), new SimpleMeterRegistry());
        registryA.initialLoad();
        registryB.initialLoad();
        assertThat(priceOn(registryB)).isEqualByComparingTo("0.000150");   // B serves price P

        AtomicInteger published = new AtomicInteger();
        subscribers = new RedisMessageListenerContainer();
        subscribers.setConnectionFactory(redisFactory);
        subscribers.afterPropertiesSet();
        subscribers.start();
        ChannelTopic topic = new ChannelTopic(RegistryChangePublisher.CHANNEL);
        subscribers.addMessageListener((m, p) -> registryA.reload(), topic);   // the writer hears itself
        subscribers.addMessageListener((m, p) -> registryB.reload(), topic);   // the OTHER instance
        subscribers.addMessageListener((m, p) -> published.incrementAndGet(), topic);
        Thread.sleep(300);   // let the subscription establish before any publish

        // ── The centerpiece: control-plane write on A's path → B reflects P' , no restart, no TTL ──
        tx.executeWithoutResult(s -> {
            RegistryModel row = models.findAll().stream().filter(m -> m.getModelId().equals("gpt-live")).findFirst().orElseThrow();
            row.setInputPer1k(new BigDecimal("0.000999"));                 // price P'
            models.save(row);
            versions.bump();
            long next = versions.currentVersion().orElseThrow();
            publisher.publishChanged(next);                                // after-commit, inside the tx
        });

        awaitPrice(registryB, "0.000999");                                 // pushed, not restarted/expired
        // A hears the same publish on its OWN listener, and the version assertion below reads A.
        // Waiting only on B left that read racing the reload: B could be current while A was still
        // on version 1, which reddened this test roughly one run in four for reasons that had
        // nothing to do with propagation.
        awaitPrice(registryA, "0.000999");
        assertThat(published.get()).isEqualTo(1);

        // Version convergence is a dashboard fact: both instances on the SAME DB version, neither
        // on the -1 yaml-seed sentinel.
        assertThat(registryA.snapshot().version())
                .isEqualTo(registryB.snapshot().version())
                .isEqualTo(2L)
                .isNotNegative();

        // ── After-commit discipline: a rolled-back write publishes NOTHING and moves NO instance ──
        tx.executeWithoutResult(s -> {
            RegistryModel row = models.findAll().stream().filter(m -> m.getModelId().equals("gpt-live")).findFirst().orElseThrow();
            row.setInputPer1k(new BigDecimal("0.000111"));
            models.save(row);
            versions.bump();
            publisher.publishChanged(99L);
            s.setRollbackOnly();                                           // the write never commits
        });
        Thread.sleep(500);   // long enough for any (wrong) publish to have landed

        assertThat(published.get()).as("rolled-back write must publish nothing").isEqualTo(1);
        assertThat(priceOn(registryB)).isEqualByComparingTo("0.000999");   // B unmoved
        assertThat(registryB.snapshot().version()).isEqualTo(2L);
        assertThat(models.findAll().stream().filter(m -> m.getModelId().equals("gpt-live")).findFirst().orElseThrow()
                .getInputPer1k()).isEqualByComparingTo("0.000999");        // and the DB rolled back
    }

    private static BigDecimal priceOn(ModelRegistry registry) {
        return registry.snapshot().entry("gpt-live").inputPer1k();
    }

    /** Polls B (≤3s) until the price flips — push-only: the snapshot has no TTL to wait out. */
    private void awaitPrice(ModelRegistry registry, String expected) throws InterruptedException {
        BigDecimal want = new BigDecimal(expected);
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            if (priceOn(registry).compareTo(want) == 0) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(priceOn(registry)).isEqualByComparingTo(want);
    }

    private static RegistrySeed yamlSeed() {
        var catalog = new CatalogProperties(Map.of());
        var pricing = new PricingProperties(Map.of());
        var aliases = new ModelAliasProperties(Map.of());
        var routing = new RoutingProperties(List.of(), "openai", Map.of(), null, null, null, false, Map.of());
        var providers = new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2");
        return new RegistrySeed(catalog, pricing, aliases, routing, providers);
    }
}
