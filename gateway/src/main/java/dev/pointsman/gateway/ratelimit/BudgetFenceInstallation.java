package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.config.SharedJobLock;
import dev.pointsman.gateway.redis.RedisScriptExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * THE ONE-TIME ADOPTION of cost counters that existed before the budget fence (decided 14 September 2026: adopt
 * once at boot, rather than fencing every existing tag until an operator attests).
 *
 * <h2>What it does, once per deployment</h2>
 * Under the shared job lock, and only while {@code budget_fence_install} has no row: SCAN the counter Redis for
 * cost counters (STRING keys under {@code limitrule:}), group them by hash tag, and for each tag activate generation 1
 * through {@link BudgetEpochActivator} with those counters adopted into the epoch's set, keeping each adopted balance as
 * an INSTALL evidence row. The singleton row then closes the door: no later boot adopts anything, so a counter lost
 * afterwards is detected, never adopted as zero.
 *
 * <h2>Through the activation protocol</h2>
 * The adopted counters ride step A2 into an INACTIVE epoch, which admits traffic only after PostgreSQL records ACTIVE.
 * An interrupted adoption leaves ACTIVATING, which a later run or replica takes over after the lease and re-adopts
 * ({@code SADD} is idempotent). Two replicas installing concurrently compete at the claim; one activates each tag.
 *
 * <h2>The exposure, stated</h2>
 * Adoption cannot prove the pre-upgrade counters were complete: a Redis loss before this upgrade is adopted as it
 * stands, once. A tag already activated before this ran (the new-tag path on a replica that booted first) keeps its own
 * epoch; an unadopted counter on it fences rather than reading as zero ({@code z} in the reserve script).
 *
 * <h2>Why before traffic</h2>
 * {@link SmartInitializingSingleton} runs after every singleton exists and before the embedded server starts
 * accepting requests, so a first request on this instance cannot race the adoption.
 */
@Component
public class BudgetFenceInstallation implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(BudgetFenceInstallation.class);
    static final String JOB = "budget-fence-install";

    private final JdbcTemplate jdbc;
    private final ObjectProvider<RedisScriptExecutor> redis;
    private final SharedJobLock lock;
    private final BudgetTrustStore trustStore;
    private final BudgetEpochActivator activator;
    private volatile boolean done;

    public BudgetFenceInstallation(JdbcTemplate jdbc, ObjectProvider<RedisScriptExecutor> redis, SharedJobLock lock,
                                   BudgetTrustStore trustStore, io.micrometer.core.instrument.MeterRegistry meters) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.lock = lock;
        this.trustStore = trustStore;
        this.activator = new BudgetEpochActivator(trustStore, meters, java.time.Clock.systemUTC());
    }

    @Override
    public void afterSingletonsInstantiated() {
        attempt();
    }

    /**
     * Retried every minute until it has run. A boot with the counter store or the database unreachable still
     * starts: until installation succeeds, an unadopted pre-fence counter refuses rather than reading as zero
     * ({@code z} in the reserve script), so the delay costs availability for those tags, never correctness.
     */
    @org.springframework.scheduling.annotation.Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    public void retry() {
        if (!done) {
            attempt();
        }
    }

    void attempt() {
        RedisScriptExecutor executor = redis.getIfAvailable();
        if (executor == null) {
            done = true;   // no counter store configured: nothing to adopt, ever
            return;
        }
        try {
            if (installed()) {
                done = true;
                return;
            }
            lock.runExclusively(JOB, () -> {
                if (!installed()) {
                    install(executor);
                }
            });
            done = installed();
        } catch (RuntimeException e) {
            log.warn("budget fence installation not run yet ({}); retrying every minute. Until it runs, budget "
                    + "counters that predate the fence refuse 503 budget_recovering instead of being adopted.",
                    e.toString());
        }
    }

    private boolean installed() {
        Integer rows = jdbc.queryForObject("select count(*) from budget_fence_install", Integer.class);
        return rows != null && rows > 0;
    }

    void install(RedisScriptExecutor executor) {
        Map<String, List<String>> byTag = new LinkedHashMap<>();
        for (String key : executor.scanStringKeys("{*}:" + LimitRuleEngine.KEY_PREFIX + "*")) {
            int close = key.indexOf('}');
            if (key.startsWith("{") && close > 1) {
                byTag.computeIfAbsent(key.substring(1, close), t -> new ArrayList<>()).add(key);
            }
        }
        int counters = 0;
        for (Map.Entry<String, List<String>> tag : byTag.entrySet()) {
            JdbcBudgetTrustStore.insertGenerationOne(jdbc, tag.getKey());
            BudgetTrustStore.State state = trustStore.read(tag.getKey());
            if (state.generation() != 1 || state.activation() == BudgetTrustStore.Activation.ACTIVE) {
                // Already activated (the new-tag path on a replica that booted first): its epoch is not ours to
                // rewrite. An unadopted counter on it fences rather than reading as zero.
                log.warn("budget fence installation: tag {} is already {} at generation {}; its {} pre-fence "
                        + "counter(s) were not adopted and fence if used", tag.getKey(), state.activation(),
                        state.generation(), tag.getValue().size());
                continue;
            }
            BudgetEpochActivator.Outcome outcome = activator.activate(executor, tag.getKey(), tag.getValue());
            if (outcome != BudgetEpochActivator.Outcome.ACTIVE) {
                log.warn("budget fence installation: tag {} activation {}; its {} pre-fence counter(s) were not "
                        + "adopted by this run", tag.getKey(), outcome, tag.getValue().size());
                continue;
            }
            for (String key : tag.getValue()) {
                String value = executor.get(key);
                long micros = value == null ? 0 : Math.max(0, Long.parseLong(value));
                try {
                    jdbc.update("insert into budget_counter_init (counter_key, generation, tag, bucket_id, "
                            + "initial_micros, basis, created_at) values (?, 1, ?, ?, ?, 'INSTALL', current_timestamp)",
                            key, tag.getKey(), key.substring(key.lastIndexOf(':') + 1), micros);
                } catch (org.springframework.dao.DuplicateKeyException recorded) {
                    // an earlier interrupted run kept this evidence row already
                }
            }
            counters += tag.getValue().size();
        }
        String runId = String.valueOf(executor.serverRunId());
        try {
            jdbc.update("insert into budget_fence_install (id, installed_at, redis_run_id, tags_adopted, counters_adopted) "
                    + "values (1, current_timestamp, ?, ?, ?)", runId, byTag.size(), counters);
        } catch (org.springframework.dao.DuplicateKeyException already) {
            return;   // another instance finished first
        }
        log.info("budget fence installed: {} tag(s), {} pre-fence cost counter(s) adopted as generation 1",
                byTag.size(), counters);
    }
}
