package dev.pointsman.gateway.cache;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M-3's wire vocabulary: the all-marker and a tenant id stay distinguishable, and the door's glob
 * refusal (8.19) is the wire's glob refusal - one pattern, applied on both sides.
 */
class CacheInvalidationMessageTest {

    @Test
    void theAllMarkerAndATenantAreDistinctOnTheWireAndRoundTrip() {
        assertThat(CacheInvalidationMessage.all().wire()).isEqualTo("all");
        assertThat(CacheInvalidationMessage.tenant("acme").wire()).isEqualTo("tenant:acme");
        assertThat(CacheInvalidationMessage.parse("all").kind()).isEqualTo(CacheInvalidationMessage.Kind.ALL);
        var t = CacheInvalidationMessage.parse("tenant:acme");
        assertThat(t.kind()).isEqualTo(CacheInvalidationMessage.Kind.TENANT);
        assertThat(t.tenant()).isEqualTo("acme");
        // A tenant literally named "all" is a tenant, never the all-marker.
        assertThat(CacheInvalidationMessage.parse("tenant:all").kind()).isEqualTo(CacheInvalidationMessage.Kind.TENANT);
    }

    @Test
    void aGlobInTheTenantIsRefusedOnTheWireExactlyAsTheDoorRefusesIt() {
        for (String glob : new String[] {"*", "acme*", "?", "[a-z]", "a\\b", "tenant:*"}) {
            String raw = glob.startsWith("tenant:") ? glob : "tenant:" + glob;
            var m = CacheInvalidationMessage.parse(raw);
            assertThat(m.refused()).as(raw).isTrue();
            assertThat(m.reason()).contains("glob");
            // the same pattern the door applies
            String id = raw.substring("tenant:".length());
            assertThat(CacheInvalidationMessage.GLOB_METACHARACTER.matcher(id).find()).as(id).isTrue();
        }
        assertThatThrownBy(() -> CacheInvalidationMessage.tenant("acme*").wire())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anythingOutsideTheTwoFormsIsRefusedNotGuessed() {
        assertThat(CacheInvalidationMessage.parse(null).refused()).isTrue();
        assertThat(CacheInvalidationMessage.parse("").refused()).isTrue();
        assertThat(CacheInvalidationMessage.parse("tenant:").refused()).isTrue();
        assertThat(CacheInvalidationMessage.parse("tenant:   ").refused()).isTrue();
        assertThat(CacheInvalidationMessage.parse("*").refused()).isTrue();
        assertThat(CacheInvalidationMessage.parse("ALL").refused()).isTrue();
        assertThat(CacheInvalidationMessage.parse("flush everything").refused()).isTrue();
    }
}
