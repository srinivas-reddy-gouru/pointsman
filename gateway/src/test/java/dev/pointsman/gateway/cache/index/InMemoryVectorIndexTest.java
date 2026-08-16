package dev.pointsman.gateway.cache.index;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryVectorIndexTest {

    private static final Duration TTL = Duration.ofHours(1);
    private static final float[] A = {1f, 0f, 0f};
    private static final float[] B = {0f, 1f, 0f};

    @Test
    void exactVectorMatchesAboveThreshold() {
        var index = new InMemoryVectorIndex();
        index.upsert("t:sem:text", "id1", A, Map.of("k", "v"), TTL);

        List<VectorIndex.VectorHit> hits = index.query("t:sem:text", A, 5, 0.92);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).id()).isEqualTo("id1");
        assertThat(hits.get(0).similarity()).isCloseTo(1.0, org.assertj.core.api.Assertions.within(1e-6));
        assertThat(hits.get(0).metadata()).containsEntry("k", "v");
    }

    @Test
    void orthogonalVectorBelowThresholdIsNotReturned() {
        var index = new InMemoryVectorIndex();
        index.upsert("t:sem:text", "id1", A, Map.of(), TTL);
        assertThat(index.query("t:sem:text", B, 5, 0.92)).isEmpty();
    }

    @Test
    void namespacesAreIsolated() {
        var index = new InMemoryVectorIndex();
        index.upsert("tenantA:sem:text", "id1", A, Map.of(), TTL);
        assertThat(index.query("tenantB:sem:text", A, 5, 0.92)).isEmpty();
    }

    @Test
    void expiredEntryIsNotReturned() {
        var index = new InMemoryVectorIndex();
        index.upsert("t:sem:text", "id1", A, Map.of(), Duration.ZERO); // expiresAt == now → expired
        assertThat(index.query("t:sem:text", A, 5, 0.0)).isEmpty();
    }

    @Test
    void hitsAreSortedByDescendingSimilarityAndTopKLimited() {
        var index = new InMemoryVectorIndex();
        index.upsert("t:sem:text", "near",  new float[]{1f, 0.05f, 0f}, Map.of(), TTL);
        index.upsert("t:sem:text", "exact", A,                          Map.of(), TTL);

        List<VectorIndex.VectorHit> hits = index.query("t:sem:text", A, 1, 0.0);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).id()).isEqualTo("exact"); // highest similarity wins under topK=1
    }

    @Test
    void deleteByPrefixRemovesTenantNamespaces() {
        var index = new InMemoryVectorIndex();
        index.upsert("tenantA:sem:text",  "id1", A, Map.of(), TTL);
        index.upsert("tenantA:sem:image", "id2", A, Map.of(), TTL);
        index.upsert("tenantB:sem:text",  "id3", A, Map.of(), TTL);

        index.deleteByPrefix("tenantA:sem:");

        assertThat(index.query("tenantA:sem:text",  A, 5, 0.0)).isEmpty();
        assertThat(index.query("tenantA:sem:image", A, 5, 0.0)).isEmpty();
        assertThat(index.query("tenantB:sem:text",  A, 5, 0.0)).hasSize(1);
    }

    @Test
    void mismatchedDimensionsNeverMatch() {
        var index = new InMemoryVectorIndex();
        index.upsert("t:sem:text", "id1", new float[]{1f, 0f, 0f, 0f}, Map.of(), TTL);
        // cosine() returns -1.0 for differing lengths, which is below any threshold ≥ 0.
        assertThat(index.query("t:sem:text", A, 5, 0.0)).isEmpty();
    }

    @Test
    void refreshTtlExtendsAnAboutToExpireEntry() {
        var index = new InMemoryVectorIndex();
        index.upsert("t:sem:text", "id1", A, Map.of(), Duration.ZERO); // expiresAt == now
        index.refreshTtl("t:sem:text", "id1", TTL);                    // slide it out before a read removes it
        assertThat(index.query("t:sem:text", A, 5, 0.0)).hasSize(1);
    }

    @Test
    void refreshTtlToZeroExpiresEntry() {
        var index = new InMemoryVectorIndex();
        index.upsert("t:sem:text", "id1", A, Map.of(), TTL);
        index.refreshTtl("t:sem:text", "id1", Duration.ZERO);
        assertThat(index.query("t:sem:text", A, 5, 0.0)).isEmpty();
    }

    @Test
    void refreshTtlOnMissingEntryIsNoOp() {
        var index = new InMemoryVectorIndex();
        index.refreshTtl("t:sem:text", "ghost", TTL); // must not throw
        assertThat(index.query("t:sem:text", A, 5, 0.0)).isEmpty();
    }
}
