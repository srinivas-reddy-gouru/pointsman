package dev.pointsman.gateway.identity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The invalidation channel's name is FROZEN. Companion to {@code DerivationSeedPinTest}, which
 * freezes the UUID seeds; this one is a runtime key, and it lives here because the constant is
 * package-private and widening production visibility for a test would be the wrong trade.
 *
 * <p>Deliberately a plain unit test with no container gate. The first version of this assertion
 * was added to {@code IdentityStaleInvalidationRaceTest}, which is Docker-gated - so it SKIPPED,
 * and a pin that skips is not a pin. It would have sat there reading as coverage.
 */
class IdentityCacheKeysSeedPinTest {

    @Test
    @DisplayName("illg:identity:invalidate is frozen - renaming it deafens a rolling deploy")
    void invalidationChannelSeedIsFrozen() {
        // Every instance subscribes to this channel BY NAME. Rename it and a mixed-version fleet
        // stops hearing each other's invalidations mid-deploy: old instances keep serving
        // identities the new ones just revoked. Pinned as a LITERAL, so a consistent sweep that
        // renames publisher and subscriber together still fails here - which is the point.
        assertThat(IdentityCacheKeys.INVALIDATE_CHANNEL).isEqualTo("illg:identity:invalidate");
    }
}
