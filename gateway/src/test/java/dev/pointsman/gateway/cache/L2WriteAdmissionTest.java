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
}
