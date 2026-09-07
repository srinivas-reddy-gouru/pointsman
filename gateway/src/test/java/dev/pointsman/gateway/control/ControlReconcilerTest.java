package dev.pointsman.gateway.control;

import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The missed-message backstop for {@code control.changed} (M-1), the registry reconciler test's
 * shape: pub/sub is fire-and-forget and the snapshots have no TTL, so an instance that missed a
 * publish must converge within one interval through the version-compare poll, and a converged
 * instance must pay only the single-row probe.
 */
class ControlReconcilerTest {

    private final ControlVersionRepository versions = mock(ControlVersionRepository.class);
    private final LimitRuleSnapshot rules = mock(LimitRuleSnapshot.class);
    private final GuardrailSettings guardrails = mock(GuardrailSettings.class);
    private final ControlPlaneSnapshots snapshots = new ControlPlaneSnapshots(rules, null, guardrails, null);
    private final ControlReconciler reconciler = new ControlReconciler(snapshots, versions);

    @Test
    @DisplayName("an instance that missed the publish converges on the next poll - every snapshot reloads")
    void anInstanceThatMissedThePublishConvergesOnTheNextPoll() {
        snapshots.reloadAll(1L);                                   // what this instance reflects
        when(versions.currentVersion()).thenReturn(Optional.of(2L));   // what the DB says

        reconciler.reconcile();

        assertThat(snapshots.version()).isEqualTo(2L);
        verify(rules, times(2)).reload();          // once at 1, once for the missed 2
        verify(guardrails, times(2)).reload();
    }

    @Test
    @DisplayName("a converged instance polls only the version row and reloads nothing")
    void aConvergedInstancePollsOnlyTheVersionRow() {
        snapshots.reloadAll(3L);
        when(versions.currentVersion()).thenReturn(Optional.of(3L));

        reconciler.reconcile();
        reconciler.reconcile();

        verify(rules, times(1)).reload();          // the initial reflect only
        verify(versions, times(2)).currentVersion();
    }

    @Test
    @DisplayName("a DB that cannot answer leaves the snapshots alone")
    void anUnreachableDbLeavesTheSnapshotsAlone() {
        snapshots.reloadAll(1L);
        when(versions.currentVersion()).thenThrow(new RuntimeException("db down"));

        reconciler.reconcile();

        verify(rules, times(1)).reload();          // the initial reflect only - the failed probe reloads nothing
        verify(guardrails, times(1)).reload();
    }
}
