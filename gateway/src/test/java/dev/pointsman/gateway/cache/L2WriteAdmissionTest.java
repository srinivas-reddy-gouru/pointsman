package dev.pointsman.gateway.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Redis tier's bound, decided (15 September four-hour soak: the index grew without limit). No Redis here; the
 *  Redis-backed half is {@code L2WriteAdmissionRedisTest}. */
class L2WriteAdmissionTest {

    private static final Map<String, String> BOUNDED = Map.of("maxmemory", "1073741824", "maxmemory-policy", "allkeys-lru");

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @Test
    void theStoreCheckPassesOnlyWithAMemoryBoundAndAnAllkeysPolicy() {
        assertThat(L2WriteAdmission.storeCheck("1073741824", "allkeys-lru").passing()).isTrue();
        assertThat(L2WriteAdmission.storeCheck("1073741824", "allkeys-lfu").passing()).isTrue();
        assertThat(L2WriteAdmission.storeCheck("0", "allkeys-lru").passing()).as("no memory bound").isFalse();
        assertThat(L2WriteAdmission.storeCheck("1073741824", "noeviction").passing()).isFalse();
        assertThat(L2WriteAdmission.storeCheck("1073741824", "volatile-lru").passing())
                .as("volatile-* never evicts a cache hash whose expiry command failed").isFalse();
        assertThat(L2WriteAdmission.storeCheck(null, null).failures()).hasSize(2);
    }

    @Test
    void writesStayClosedUntilTheFirstCheck() {
        L2WriteAdmission admission = new L2WriteAdmission(() -> 0, () -> BOUNDED, 10, "report", meters);
        assertThat(admission.admitsWrite()).isFalse();
        assertThat(admission.reason()).isEqualTo("not_checked");
        admission.check();
        assertThat(admission.admitsWrite()).isTrue();
    }

    @Test
    void theGuardClosesAtTheCapAndReopensBelowIt() {
        AtomicLong documents = new AtomicLong(9);
        L2WriteAdmission admission = new L2WriteAdmission(documents::get, () -> BOUNDED, 10, "report", meters);
        admission.check();
        assertThat(admission.admitsWrite()).isTrue();

        documents.set(10);
        admission.check();
        assertThat(admission.admitsWrite()).isFalse();
        assertThat(admission.reason()).isEqualTo("full");

        documents.set(7);
        admission.check();
        assertThat(admission.admitsWrite()).as("expiry or eviction brought the index back under the cap").isTrue();
        assertThat(meters.get("gateway.cache.l2.documents").gauge().value()).isEqualTo(7.0);
    }

    @Test
    void anUnreadableDocumentCountClosesWrites() {
        L2WriteAdmission admission = new L2WriteAdmission(() -> {
            throw new IllegalStateException("cache Redis unreachable");
        }, () -> BOUNDED, 10, "report", meters);
        admission.check();
        assertThat(admission.admitsWrite()).isFalse();
        assertThat(admission.reason()).isEqualTo("size_unknown");
    }

    @Test
    void enforcedStoreChecksCloseWritesAndReportedOnesDoNot() {
        Map<String, String> unbounded = Map.of("maxmemory", "0", "maxmemory-policy", "noeviction");

        L2WriteAdmission reported = new L2WriteAdmission(() -> 0, () -> unbounded, 10, "report", new SimpleMeterRegistry());
        reported.check();
        assertThat(reported.admitsWrite()).isTrue();
        assertThat(reported.health().getDetails()).containsEntry("storeChecksPassing", false);

        L2WriteAdmission enforced = new L2WriteAdmission(() -> 0, () -> unbounded, 10, "enforce", new SimpleMeterRegistry());
        enforced.check();
        assertThat(enforced.admitsWrite()).isFalse();
        assertThat(enforced.reason()).isEqualTo("store_checks");
    }

    /** Review of the stores smoke: fixed-delay checks can stop running (a shared scheduler thread held by another job);
     *  an open decision must not outlive them. */
    @Test
    void aStaleDecisionClosesWritesUntilTheNextCheck() {
        AtomicLong now = new AtomicLong(1_000_000);
        L2WriteAdmission admission = new L2WriteAdmission(() -> 0, () -> BOUNDED, 10, "report", meters, 30_000, now::get);
        admission.check();
        assertThat(admission.admitsWrite()).isTrue();

        now.addAndGet(30_001);
        assertThat(admission.admitsWrite()).as("the checks stopped running: the open decision expired").isFalse();
        assertThat(admission.reason()).isEqualTo("stale");

        admission.check();
        assertThat(admission.admitsWrite()).isTrue();
    }

    @Test
    void aNonPositiveDocumentCapIsRefused() {
        assertThatThrownBy(() -> new L2WriteAdmission(() -> 0, () -> BOUNDED, 0, "report", meters))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── a BOUNDED run of unreadable counts (20 September: one timed-out read cost a whole check interval) ────────

    /** The count comes from an FT.SEARCH against the index, which on a busy single-core cache store occasionally
     *  exceeds the operation timeout. Closing writes for a whole interval on ONE such sample cost the 20 September
     *  six-hour run about four percent of its write availability while the store sat at a third of its cap. */
    private L2WriteAdmission tolerating(AtomicLong count, int tolerance, long maxDocuments) {
        return new L2WriteAdmission(() -> {
            long v = count.get();
            if (v < 0) throw new IllegalStateException("cache Redis timed out reading the count");
            return v;
        }, () -> BOUNDED, maxDocuments, "report", meters, 30_000, System::currentTimeMillis, tolerance);
    }

    @Test
    void aSingleUnreadableCountIsToleratedOnceAGoodCountHasBeenSeenWellUnderTheCap() {
        AtomicLong count = new AtomicLong(100);
        L2WriteAdmission admission = tolerating(count, 3, 1000);
        admission.check();
        assertThat(admission.admitsWrite()).isTrue();

        count.set(-1);
        admission.check();
        assertThat(admission.admitsWrite()).as("one missed read must not take writes offline").isTrue();
        assertThat(admission.reason()).isEqualTo("size_unknown_tolerated");
    }

    @Test
    void theToleranceIsBoundedAndWritesCloseOnceItIsExhausted() {
        AtomicLong count = new AtomicLong(100);
        L2WriteAdmission admission = tolerating(count, 3, 1000);
        admission.check();
        count.set(-1);
        for (int i = 1; i <= 3; i++) {
            admission.check();
            assertThat(admission.admitsWrite()).as("tolerated miss " + i).isTrue();
        }
        admission.check();
        assertThat(admission.admitsWrite()).as("the fourth consecutive miss closes writes").isFalse();
        assertThat(admission.reason()).isEqualTo("size_unknown");
    }

    @Test
    void aSuccessfulReadResetsTheTolerance() {
        AtomicLong count = new AtomicLong(100);
        L2WriteAdmission admission = tolerating(count, 1, 1000);
        admission.check();
        count.set(-1);
        admission.check();
        assertThat(admission.admitsWrite()).isTrue();
        count.set(120);
        admission.check();
        assertThat(admission.reason()).isEqualTo("open");
        count.set(-1);
        admission.check();
        assertThat(admission.admitsWrite()).as("the run of misses starts again from zero").isTrue();
    }

    @Test
    void anUnreadableCountNearTheCapClosesWritesImmediately() {
        // Near the cap the number is exactly what matters, so nothing is tolerated there.
        AtomicLong count = new AtomicLong(950);
        L2WriteAdmission admission = tolerating(count, 3, 1000);
        admission.check();
        assertThat(admission.admitsWrite()).isTrue();
        count.set(-1);
        admission.check();
        assertThat(admission.admitsWrite()).as("at 95 percent of the cap an unknown count is not tolerated").isFalse();
        assertThat(admission.reason()).isEqualTo("size_unknown");
    }

    @Test
    void aZeroToleranceRefusesEveryUnreadableCountAndANegativeOneIsRefusedAtConstruction() {
        AtomicLong count = new AtomicLong(100);
        L2WriteAdmission strict = tolerating(count, 0, 1000);
        strict.check();
        count.set(-1);
        strict.check();
        assertThat(strict.admitsWrite()).isFalse();
        assertThatThrownBy(() -> tolerating(count, -1, 1000))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("size-unknown-tolerance");
    }

    // ---- an UNREADABLE configuration is not a FAILING configuration -------------------------------
    // Every store_checks closure in the 20 September six-hour run was a RedisCommandTimeoutException on the
    // CONFIG GET, and not one reported an actual misconfiguration. The gate was closing writes on the absence
    // of evidence. These pin the distinction, including the cases that must still close at once.

    private static L2WriteAdmission.Tolerance after(int unreadableConfigs, boolean lastPassed) {
        return new L2WriteAdmission.Tolerance(0, 3, 1_000L, unreadableConfigs, lastPassed);
    }

    @Test
    void aConfigurationThatCouldNotBeReadIsToleratedWhileTheLastOneReadPassed() {
        var decision = L2WriteAdmission.decide(500, 200_000,
                L2WriteAdmission.StoreCheck.unreadable("RedisCommandTimeoutException"),
                L2WriteAdmission.Mode.ENFORCE, 1L, after(1, true));

        assertThat(decision.admits()).isTrue();
        assertThat(decision.reason()).isEqualTo("store_checks_unreadable_tolerated");
    }

    @Test
    void anUnreadableConfigurationClosesWritesOnceTheToleranceIsSpent() {
        var decision = L2WriteAdmission.decide(500, 200_000,
                L2WriteAdmission.StoreCheck.unreadable("RedisCommandTimeoutException"),
                L2WriteAdmission.Mode.ENFORCE, 1L, after(4, true));

        assertThat(decision.admits()).isFalse();
        assertThat(decision.reason()).isEqualTo("store_checks");
    }

    @Test
    void aConfigurationThatWasReadAndFailedClosesWritesImmediately() {
        // maxmemory 0 and noeviction: read successfully, and genuinely wrong. No tolerance applies.
        var failing = L2WriteAdmission.storeCheck("0", "noeviction");
        assertThat(failing.readable()).isTrue();

        var decision = L2WriteAdmission.decide(500, 200_000, failing,
                L2WriteAdmission.Mode.ENFORCE, 1L, after(0, true));

        assertThat(decision.admits()).isFalse();
        assertThat(decision.reason()).isEqualTo("store_checks");
    }

    @Test
    void anUnreadableConfigurationClosesWritesWhenNoConfigurationHasEverPassed() {
        // Nothing has been read successfully yet, so there is no good state to presume has continued.
        var decision = L2WriteAdmission.decide(500, 200_000,
                L2WriteAdmission.StoreCheck.unreadable("RedisCommandTimeoutException"),
                L2WriteAdmission.Mode.ENFORCE, 1L, after(1, false));

        assertThat(decision.admits()).isFalse();
        assertThat(decision.reason()).isEqualTo("store_checks");
    }

    @Test
    void anUnreadableConfigurationStillClosesWritesWhenTheStoreIsAlsoFull() {
        // Tolerating the configuration must not tolerate the document cap as well.
        var decision = L2WriteAdmission.decide(200_000, 200_000,
                L2WriteAdmission.StoreCheck.unreadable("RedisCommandTimeoutException"),
                L2WriteAdmission.Mode.ENFORCE, 1L, after(1, true));

        assertThat(decision.admits()).isFalse();
        assertThat(decision.reason()).isEqualTo("full");
    }

    @Test
    void reportModeIsUnaffectedByAnUnreadableConfiguration() {
        var decision = L2WriteAdmission.decide(500, 200_000,
                L2WriteAdmission.StoreCheck.unreadable("RedisCommandTimeoutException"),
                L2WriteAdmission.Mode.REPORT, 1L, after(9, false));

        assertThat(decision.admits()).isTrue();
        assertThat(decision.reason()).isEqualTo("open");
    }

    @Test
    void theEightArgumentOverloadStillClosesOnAnUnreadableConfiguration() {
        // The older signature tolerates nothing on the configuration, so existing callers keep their behaviour.
        var decision = L2WriteAdmission.decide(500, 200_000,
                L2WriteAdmission.StoreCheck.unreadable("RedisCommandTimeoutException"),
                L2WriteAdmission.Mode.ENFORCE, 1L, 0, 3, 1_000L);

        assertThat(decision.admits()).isFalse();
        assertThat(decision.reason()).isEqualTo("store_checks");
    }
}
