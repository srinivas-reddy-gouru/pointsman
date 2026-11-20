package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.identity.AuthRedis;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The publisher half of registry propagation — the bridge from a control-plane write to every
 * instance's data plane. Publishes on {@value #CHANNEL} (its own channel, deliberately separate from
 * the identity-invalidation channel: different plane, different subscribers, different blast
 * radius); {@link RegistryChangedListener} on every instance reacts with {@code ModelRegistry.reload()}.
 *
 * <p><b>After-commit discipline</b> (the {@code IdentityInvalidator} rule, same reasoning): inside a
 * transaction the publish is deferred via {@link TransactionSynchronization#afterCommit()} — a
 * rolled-back registry write publishes nothing, a committed one always publishes, and a subscriber
 * reloading "too fast" can never read the pre-commit row state. Without an active transaction (plain
 * calls in tests) the write is already durable, so it fires immediately.
 *
 * <p>Present only when Redis is enabled; single-instance dev mutates and reloads in-process.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class RegistryChangePublisher {

    /** Separate from the identity-invalidation channel by design. */
    public static final String CHANNEL = "registry.changed";

    private static final Logger log = LoggerFactory.getLogger(RegistryChangePublisher.class);

    private final AuthRedis redis;

    public RegistryChangePublisher(AuthRedis redis) {
        this.redis = redis;
    }

    /**
     * Announce a committed registry mutation to every instance. The payload is the post-mutation
     * {@code registry_version} — subscribers reload regardless; the number is for log correlation.
     */
    public void publishChanged(long version) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    doPublish(version);
                }
            });
        } else {
            doPublish(version);
        }
    }

    private void doPublish(long version) {
        redis.publish(CHANNEL, Long.toString(version));
        log.info("registry.changed published (version {})", version);
    }
}
