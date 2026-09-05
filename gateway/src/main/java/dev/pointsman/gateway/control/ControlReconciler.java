package dev.pointsman.gateway.control;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The missed-message backstop for {@code control.changed} (M-1), the registry reconciler's shape:
 * pub/sub is fire-and-forget and the snapshots have no TTL, so an instance that missed a publish
 * converges within one interval through a version-compare poll against the single
 * {@code control_version} row - one cheap SELECT a minute, a reload only when the numbers differ.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class ControlReconciler {

    private static final Logger log = LoggerFactory.getLogger(ControlReconciler.class);

    private final ControlPlaneSnapshots snapshots;
    private final ControlVersionRepository versions;

    public ControlReconciler(ControlPlaneSnapshots snapshots, ControlVersionRepository versions) {
        this.snapshots = snapshots;
        this.versions = versions;
    }

    @Scheduled(fixedDelayString = "${pointsman.control.reconcile-interval-ms:60000}",
               initialDelayString = "${pointsman.control.reconcile-interval-ms:60000}")
    public void reconcile() {
        long dbVersion;
        try {
            dbVersion = versions.currentVersion().orElse(0L);
        } catch (RuntimeException dbUnreachable) {
            log.debug("Control reconcile: version probe failed ({}) - DB unreachable, staying on the "
                    + "current snapshots (version {})", dbUnreachable.toString(), snapshots.version());
            return;
        }
        if (dbVersion != snapshots.version()) {
            log.warn("Control reconcile: DB is at control_version {} but this instance reflects {} - a "
                    + "control.changed publish was missed; reloading the four snapshots now (staleness "
                    + "is bounded by the reconcile interval)", dbVersion, snapshots.version());
            snapshots.reloadAll(dbVersion);
        }
    }
}
