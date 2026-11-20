package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.limit.LimitAction;
import dev.pointsman.gateway.core.limit.LimitAmount;
import dev.pointsman.gateway.core.limit.LimitAttribute;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.core.limit.LimitWindow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The snapshot: rules keyed by the scope they attach at, loaded whole, swapped on reload,
 *  boot-guarded (an unreadable table is an EMPTY snapshot, never a bricked gateway). */
class LimitRuleSnapshotTest {

    private static LimitRule ruleAt(UUID scope, String budget) {
        return new LimitRule(UUID.randomUUID(), scope, Map.of(), List.of(),
                LimitAmount.REQUESTS, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    @Test
    @DisplayName("rules load keyed by scope; a scope with none answers empty")
    void rulesKeyedByScope() {
        UUID scopeA = UUID.randomUUID();
        UUID scopeB = UUID.randomUUID();
        LimitRule a1 = ruleAt(scopeA, "10");
        LimitRule a2 = ruleAt(scopeA, "20");
        LimitRule b = ruleAt(scopeB, "30");
        var repo = mock(LimitRuleRepository.class);
        when(repo.findAll()).thenReturn(List.of(
                LimitRuleEntity.fromDomain(a1), LimitRuleEntity.fromDomain(a2),
                LimitRuleEntity.fromDomain(b)));

        LimitRuleSnapshot snapshot = new LimitRuleSnapshot(repo);
        snapshot.reload();

        assertThat(snapshot.rulesAt(scopeA)).containsExactlyInAnyOrder(a1, a2);
        assertThat(snapshot.rulesAt(scopeB)).containsExactly(b);
        assertThat(snapshot.rulesAt(UUID.randomUUID())).isEmpty();
    }

    @Test
    @DisplayName("reload swaps the whole snapshot - a removed rule is gone after, not lingering")
    void reloadSwapsWholesale() {
        UUID scope = UUID.randomUUID();
        LimitRule first = ruleAt(scope, "10");
        LimitRule second = ruleAt(scope, "99");
        var repo = mock(LimitRuleRepository.class);
        when(repo.findAll())
                .thenReturn(List.of(LimitRuleEntity.fromDomain(first)))
                .thenReturn(List.of(LimitRuleEntity.fromDomain(second)));

        LimitRuleSnapshot snapshot = new LimitRuleSnapshot(repo);
        snapshot.reload();
        assertThat(snapshot.rulesAt(scope)).containsExactly(first);

        snapshot.reload();
        assertThat(snapshot.rulesAt(scope)).as("one read, one swap - never a merge").containsExactly(second);
    }

    @Test
    @DisplayName("an unreadable table at boot leaves an EMPTY snapshot and never bricks the gateway")
    void bootIsGuarded() {
        var repo = mock(LimitRuleRepository.class);
        when(repo.findAll()).thenThrow(new IllegalStateException("db down"));

        LimitRuleSnapshot snapshot = new LimitRuleSnapshot(repo);
        assertThatCode(snapshot::initialLoad).doesNotThrowAnyException();
        assertThat(snapshot.rulesAt(UUID.randomUUID())).isEmpty();
    }

    /**
     * Multi-instance slice B, found by its estate. Since M-1 a control write reloads the snapshot
     * TWICE on the writing instance: synchronously after commit, and again on the pub/sub thread
     * when its own control.changed message arrives. Two reloads that interleave can publish an
     * OLDER read over a newer one: the listener's read starts before a later write, the writer's
     * fresh reload sets, then the stale read finishes and sets last. Under load the window is
     * seconds, and RulesDecideTest's halt scene admitted a third request because the rule it had
     * just written was overwritten out of the snapshot by the previous test's message.
     *
     * <p>The scene: a reload blocked inside its read holding an OLD result; a fresh reload sets
     * NEW; the blocked one is released. The snapshot must end on NEW. Without serialized reloads
     * it ends on OLD.
     */
    @Test
    @DisplayName("a reload that started earlier can never overwrite one that read later")
    void aStaleReadNeverOvertakesAFreshOne() throws Exception {
        UUID scope = UUID.randomUUID();
        LimitRule old = ruleAt(scope, "10");
        LimitRule fresh = ruleAt(scope, "2");
        var repo = mock(LimitRuleRepository.class);
        var insideOldRead = new java.util.concurrent.CountDownLatch(1);
        var releaseOldRead = new java.util.concurrent.CountDownLatch(1);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(repo.findAll()).thenAnswer(inv -> {
            if (reads.getAndIncrement() == 0) {
                insideOldRead.countDown();
                releaseOldRead.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return List.of(LimitRuleEntity.fromDomain(old));
            }
            return List.of(LimitRuleEntity.fromDomain(fresh));
        });
        LimitRuleSnapshot snapshot = new LimitRuleSnapshot(repo);

        Thread stale = new Thread(snapshot::reload, "listener-reload");
        stale.start();
        assertThat(insideOldRead.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        Thread writer = new Thread(snapshot::reload, "writer-reload");   // the fresh reload
        writer.start();
        Thread.sleep(300);          // the writer either finished (unserialized) or is waiting
        releaseOldRead.countDown();
        stale.join(5_000);
        writer.join(5_000);

        assertThat(snapshot.rulesAt(scope))
                .as("the snapshot after both reloads settled")
                .containsExactly(fresh);
    }
}
