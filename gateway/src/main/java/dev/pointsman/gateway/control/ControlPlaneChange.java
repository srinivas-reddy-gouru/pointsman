package dev.pointsman.gateway.control;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;

/**
 * What a control-plane write door calls when it has written (M-1): the one place the version is
 * bumped, the snapshots are swapped and the change is published.
 *
 * <p>ORDERING, RULED: the writer still sees its own change synchronously. {@link #changed()} runs
 * inside the door's transaction and bumps {@code control_version} there (a rolled-back write bumps
 * nothing); after commit it reloads all four snapshots LOCALLY and then publishes, so the instance
 * that took the write honours it before its 200 leaves, exactly as the local after-commit hooks
 * always did, and every other instance learns through the channel. The alternative - every instance
 * including the writer learning through its own subscription - is more uniform and would have
 * changed the admin door's contract: a 200 for a write not yet in effect on the instance that
 * accepted it, which the admin tests, the demo scripts and any operator reading back their own
 * change all depend on. Kept, and stated.
 *
 * <p>Without a transaction (a controller writing through a store whose methods commit on their
 * own) everything happens immediately, in the same order.
 */
@Component
public class ControlPlaneChange {

    private static final Logger log = LoggerFactory.getLogger(ControlPlaneChange.class);

    private final ControlVersionRepository versions;
    private final ControlPlaneSnapshots snapshots;
    private final Optional<ControlChangePublisher> publisher;

    public ControlPlaneChange(ControlVersionRepository versions, ControlPlaneSnapshots snapshots,
                              Optional<ControlChangePublisher> publisher) {
        this.versions = versions;
        this.snapshots = snapshots;
        this.publisher = publisher;
    }

    /** A control write happened in the current transaction (or just now, without one). */
    public void changed() {
        long version = bump();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    settle(version);
                }
            });
        } else {
            settle(version);
        }
    }

    private long bump() {
        try {
            versions.bump();
            return versions.currentVersion().orElse(0L);
        } catch (RuntimeException e) {
            // The row is absent under an entity-generated schema (the H2 suite) and the bump is a
            // no-op there; a failure here must never fail the write that the version describes.
            log.debug("control_version bump unavailable ({}) - proceeding without a version", e.toString());
            return snapshots.version();
        }
    }

    private void settle(long version) {
        snapshots.reloadAll(version);
        publisher.ifPresent(p -> {
            try {
                p.publish(version);
            } catch (RuntimeException e) {
                log.warn("control.changed publish failed (version {}) - other instances converge on the "
                        + "reconciler's next poll: {}", version, e.toString());
            }
        });
    }
}
