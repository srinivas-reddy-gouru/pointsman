package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-A-CONFIGURED-SIZE-IS-THE-SIZE. The in-memory L2 body store floored its bound at 10,000
 * regardless of a smaller configured L1 size, silently - an operator set a smaller cache and
 * got a larger one with nothing saying so, the lying-control shape. The floor protected no
 * invariant (the in-memory vector index is bounded by TTL alone), so the configured value now
 * stands. RED before the fix: 500 configured, 10,000 built.
 */
class ResponseStoreHonoursConfiguredSizeTest {

    @Test
    @DisplayName("a configured L1 size below the old floor is the size the memory body store is built with")
    void aSmallConfiguredSizeIsHonoured() {
        CacheProperties props = new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(500, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
        CaffeineResponseStore store = (CaffeineResponseStore)
                new CacheBackendConfig().inMemoryResponseStore(props);
        assertThat(store.maxSize()).isEqualTo(500);
    }
}
