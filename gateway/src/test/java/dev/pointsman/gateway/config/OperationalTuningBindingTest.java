package dev.pointsman.gateway.config;

import com.github.benmanes.caffeine.cache.Cache;
import dev.pointsman.gateway.GatewayApplication;
import dev.pointsman.gateway.api.ChatCompletionsController;
import dev.pointsman.gateway.api.FeedbackController;
import dev.pointsman.gateway.cache.CacheContextClient;
import dev.pointsman.gateway.proxy.DynamicChatModelCache;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.routing.SessionAffinity;
import dev.pointsman.gateway.routing.bandit.PolicyClient;
import dev.pointsman.gateway.tenancy.LoginThrottle;
import dev.pointsman.gateway.tenancy.UsageJournal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(classes = GatewayApplication.class, properties = {
        "pointsman.cache.l1.max-weight-bytes=100000", "pointsman.bandit.enabled=true", "pointsman.bandit.params-timeout-ms=17",
        "pointsman.bandit.reward-timeout-multiplier=7", "pointsman.bandit.timeout-ms=11",
        "pointsman.bandit.breaker.window-size=13", "pointsman.bandit.breaker.half-open-calls=2",
        "pointsman.bandit.feedback-window-max-entries=19", "pointsman.auth.login-throttle.max-entries=23",
        "pointsman.cache.context.memo-max-size=29", "pointsman.cache.context.memo-ttl-ms=31000",
        "pointsman.tokens.max-concurrent-tokenizations=3", "pointsman.tokens.max-waiting-tokenizations=5",
        "pointsman.tokens.admission-wait-ms=17", "pointsman.streaming.assembly-max-chars=12345",
        "pointsman.streaming.assembly-max-tool-calls=7", "pointsman.usage.journal-replay-batch-size=11",
        "pointsman.usage.journal-replay-interval-ms=123456", "pointsman.providers.model-cache-max-entries=31",
        "pointsman.providers.close-queue-capacity=37", "pointsman.routing.affinity.max-entries=41",
        "pointsman.routing.affinity.ttl-ms=43000"})
@ActiveProfiles("test")
class OperationalTuningBindingTest {
    @Autowired ApplicationContext context;
    private Object field(Class<?> type, String name) {
        return ReflectionTestUtils.getField(context.getBean(type), name);
    }
    @Test void capacitiesReachTheConstructedConsumers() {
        assertThat(((Semaphore) field(TokenEstimator.class, "tokenizerSlots")).availablePermits()).isEqualTo(3);
        var admission = field(TokenEstimator.class, "tokenizerAdmission");
        assertThat(((Semaphore) ReflectionTestUtils.getField(admission, "waiting")).availablePermits()).isEqualTo(5);
        assertThat(ReflectionTestUtils.getField(admission, "waitMillis")).isEqualTo(17L);
        assertThat(field(ChatCompletionsController.class, "streamAssemblyMaxChars")).isEqualTo(12345);
        assertThat(field(ChatCompletionsController.class, "streamAssemblyMaxToolCalls")).isEqualTo(7);
        assertThat(field(UsageJournal.class, "replayBatchSize")).isEqualTo(11);
        assertThat(field(SessionAffinity.class, "maxEntries")).isEqualTo(41);
        assertThat(field(SessionAffinity.class, "ttlMillis")).isEqualTo(43000L);
        assertThat(field(DynamicChatModelCache.class, "maxEntries")).isEqualTo(31);
        assertThat(((ThreadPoolExecutor) field(DynamicChatModelCache.class, "closer")).getQueue().remainingCapacity()).isEqualTo(37);
        assertThat(((Cache<?, ?>) field(FeedbackController.class, "feedbackWindows")).policy().eviction().orElseThrow().getMaximum()).isEqualTo(19);
        assertThat(((Cache<?, ?>) field(LoginThrottle.class, "failures")).policy().eviction().orElseThrow().getMaximum()).isEqualTo(23);
        var cacheConfig = context.getBean(dev.pointsman.gateway.api.admin.ControlEffectiveService.class).collect().cache();
        var weightEntry = cacheConfig.stream().filter(e -> e.key().equals("pointsman.cache.l1.max-weight-bytes")).findFirst().orElseThrow();
        assertThat(weightEntry.value()).isEqualTo(100000L);
        assertThat(weightEntry.description()).contains("effective budget including max-size = 100000 bytes");
        assertThat(weightEntry.mutability()).isEqualTo("boot");
        var memo = (Cache<?, ?>) field(CacheContextClient.class, "memo");
        assertThat(memo.policy().eviction().orElseThrow().getMaximum()).isEqualTo(29);
        assertThat(memo.policy().expireAfterWrite().orElseThrow().getExpiresAfter()).isEqualTo(Duration.ofSeconds(31));
    }
    @Test void learnerBudgetsAndWindowReachItsClient() {
        assertThat(field(PolicyClient.class, "parameterTimeout")).isEqualTo(Duration.ofMillis(17));
        assertThat(field(PolicyClient.class, "rewardTimeout")).isEqualTo(Duration.ofMillis(77));
        var breaker = context.getBean(PolicyClient.class).breakerConfig();
        assertThat(breaker.getSlidingWindowSize()).isEqualTo(13);
        assertThat(breaker.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(2);
    }
}
