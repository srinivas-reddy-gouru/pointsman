package dev.pointsman.gateway.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * v1 qualification gate 7 (Q07.02, 26 September 2026). In the twelve-hour run the counter store stopped answering for
 * about 280 ms (02:53:37Z). With the shipped 250 ms command deadline, nine commands timed out; the fifth consecutive
 * failure opened {@link RedisBreaker} for its 10 s window and every capped request was refused
 * {@code 503 budget_unverifiable} for 10.2 s (445 requests). The slice-20 run had the same event (447). The owner ruled
 * (26 September 2026): the counter deadline becomes 1 s, so a sub-second stall refuses nothing, and the breaker's open
 * window 1 s, so a stall long enough to open it refuses about one second of traffic, not ten.
 *
 * <p>The stall is made the way it happened: the Redis server's main thread is blocked ({@code DEBUG SLEEP}), and the
 * command goes through the real counter connection factory built from the SHIPPED {@code application.yml} deadline.
 * Both sides are pinned: a 300 ms stall is ridden through, and a 1.5 s stall still times out (the deadline still bounds
 * a hanging store; {@code SlowRedisBudgetTest} pins the no-reply case).
 */
@Testcontainers(disabledWithoutDocker = true)
class CounterStallToleranceTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withCommand("redis-server", "--enable-debug-command", "yes")
            .withExposedPorts(6379);

    private LettuceConnectionFactory counter;
    private LettuceConnectionFactory staller;

    /** The counter endpoint exactly as the shipped application.yml defines it (no environment override). */
    static RedisProperties.Node shippedCounter() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        List<PropertySource<?>> yml = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"));
        yml.forEach(env.getPropertySources()::addLast);
        return Binder.get(env).bind("pointsman.redis.counter", RedisProperties.Node.class).get();
    }

    @BeforeEach
    void setUp() throws IOException {
        RedisProperties.Node shipped = shippedCounter();
        RedisProperties.Node here = new RedisProperties.Node(REDIS.getHost(), REDIS.getMappedPort(6379), "",
                shipped.commandTimeoutMs(), "standalone", "");
        counter = new RedisConfig().counterConnectionFactory(
                new RedisProperties(true, here, here, new RedisProperties.Pool(4, 2, 0, 100)));
        counter.afterPropertiesSet();
        counter.start();
        staller = new LettuceConnectionFactory(new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        staller.afterPropertiesSet();
        staller.start();
        new StringRedisTemplate(counter).opsForValue().set("probe", "1");   // connection established before the stall
    }

    @AfterEach
    void tearDown() {
        counter.destroy();
        staller.destroy();
    }

    /** Blocks the server's main thread for {@code seconds}, from another connection, without waiting for it. */
    private CompletableFuture<Void> stallServer(String seconds) throws InterruptedException {
        CompletableFuture<Void> running = CompletableFuture.runAsync(() -> {
            try (var c = staller.getConnection()) {
                c.execute("DEBUG", "SLEEP".getBytes(), seconds.getBytes());
            }
        });
        Thread.sleep(40);   // the DEBUG SLEEP is on the server before the counter command is sent
        return running;
    }

    @Test
    void aStallShorterThanTheShippedDeadlineIsRiddenThroughNotRefused() throws Exception {
        StringRedisTemplate template = new StringRedisTemplate(counter);
        CompletableFuture<Void> stall = stallServer("0.3");
        long started = System.nanoTime();
        String value = template.opsForValue().get("probe");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        stall.join();
        assertThat(elapsedMs).as("control: the command must actually have waited for the stalled server")
                .isGreaterThanOrEqualTo(150);
        assertThat(value).as("a 300 ms counter-store stall (the 02:53:37 event was about 280 ms) must be ridden "
                + "through by the shipped deadline, not turned into a timeout that opens the breaker").isEqualTo("1");
    }

    @Test
    void aStallLongerThanTheShippedDeadlineStillTimesOut() throws Exception {
        StringRedisTemplate template = new StringRedisTemplate(counter);
        CompletableFuture<Void> stall = stallServer("1.5");
        long started = System.nanoTime();
        assertThatThrownBy(() -> template.opsForValue().get("probe"))
                .as("the deadline still bounds a hanging counter store")
                .isInstanceOf(QueryTimeoutException.class);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        stall.join();
        assertThat(elapsedMs).isLessThan(1_500);
    }

    @Test
    void theShippedBreakerRefusesAboutOneSecondNotTen() {
        assertThat(new RedisBreaker().openMillis())
                .as("a stall long enough to open the breaker refuses capped traffic for its open window")
                .isLessThanOrEqualTo(1_000L);
    }
}
