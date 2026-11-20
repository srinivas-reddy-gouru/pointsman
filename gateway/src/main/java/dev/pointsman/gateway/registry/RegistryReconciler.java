package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.registry.admin.RegistryVersionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The missed-message backstop. Pub/sub is fire-and-forget and the snapshot has no TTL, so a publish
 * lost in a subscription gap (Redis restart, reconnect window) would otherwise leave an instance
 * stale until the next unrelated publish. Every {@code pointsman.registry.reconcile-interval-ms}
 * (default 60s) this compares the single {@code registry_version} row against the in-memory
 * snapshot's version and reloads only on a mismatch — one indexed single-row SELECT per instance
 * per minute, bounding staleness at one poll interval instead of forever.
 *
 * <p>While serving the yaml seed (-1): the version probe doubles as the DB-reachability check —
 * still unreachable → skip quietly (no reload-failure noise every minute); reachable again → the
 * poll IS the seed→truth heal path (a full reload, which also correctly stays on the seed when the
 * table is genuinely empty). Redis-gated off with the rest: the H2 seed path does not poll.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class RegistryReconciler {

    private static final Logger log = LoggerFactory.getLogger(RegistryReconciler.class);

    private final ModelRegistry registry;
    private final RegistryVersionRepository versions;

    public RegistryReconciler(ModelRegistry registry, RegistryVersionRepository versions) {
        this.registry = registry;
        this.versions = versions;
    }

    @Scheduled(fixedDelayString = "${pointsman.registry.reconcile-interval-ms:60000}",
               initialDelayString = "${pointsman.registry.reconcile-interval-ms:60000}")
    public void reconcile() {
        RegistrySnapshot snapshot = registry.snapshot();
        if (snapshot == null) {
            return;   // pre-init: boot owns the first load
        }
        long dbVersion;
        try {
            dbVersion = versions.currentVersion().orElse(0L);   // the one cheap single-row SELECT
        } catch (RuntimeException dbUnreachable) {
            log.debug("Registry reconcile: version probe failed ({}) — DB unreachable, staying on "
                    + "the current snapshot (version {})", dbUnreachable.toString(), snapshot.version());
            return;
        }
        if (snapshot.isSeed()) {
            log.info("Registry reconcile: DB reachable while serving the yaml seed — attempting the "
                    + "seed→truth heal (registry_version {})", dbVersion);
            registry.reload();
            return;
        }
        if (dbVersion != snapshot.version()) {
            log.warn("Registry reconcile: DB is at version {} but this instance serves {} — a "
                    + "registry.changed publish was missed; reloading now (staleness is bounded by "
                    + "the reconcile interval)", dbVersion, snapshot.version());
            registry.reload();
        }
    }
}
