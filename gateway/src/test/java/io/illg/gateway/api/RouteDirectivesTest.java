package io.illg.gateway.api;

import io.illg.gateway.exception.InvalidRouteDirectiveException;
import io.illg.gateway.identity.IdentityBundle;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * T-8 unit — REQ-S9-09 + D-S9-1: the one intake parse. Precedence header → per-key V12 column →
 * global default; closed enums fail loudly (400); values are case-insensitive and trimmed;
 * {@code service_tier} rides through verbatim (trimmed, blank = absent).
 */
class RouteDirectivesTest {

    private static IdentityBundle keyWith(String fallbackMode, String routePreference) {
        return new IdentityBundle(null, true, null, null, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, null, null, null, null, null,
                null, null, null, null, fallbackMode, routePreference);
    }

    @Test
    void defaultsAreAvailabilityAndBalanced() {
        RouteDirectives d = RouteDirectives.parse(null, null, null, null);
        assertThat(d.mode()).isEqualTo(RouteDirectives.Mode.AVAILABILITY);
        assertThat(d.preference()).isEqualTo(RouteDirectives.Preference.BALANCED);
        assertThat(d.serviceTier()).isNull();
        assertThat(d.modeNonDefault()).isFalse();
        assertThat(d.preferenceNonDefault()).isFalse();
    }

    @Test
    void headerBeatsKeyColumnBeatsGlobal() {
        IdentityBundle key = keyWith("consistency", "cheapest");
        // Key column applies when the header is absent…
        RouteDirectives fromKey = RouteDirectives.parse(null, null, null, key);
        assertThat(fromKey.mode()).isEqualTo(RouteDirectives.Mode.CONSISTENCY);
        assertThat(fromKey.preference()).isEqualTo(RouteDirectives.Preference.CHEAPEST);
        // …and the header overrides the key column.
        RouteDirectives fromHeader = RouteDirectives.parse("availability", "fastest", null, key);
        assertThat(fromHeader.mode()).isEqualTo(RouteDirectives.Mode.AVAILABILITY);
        assertThat(fromHeader.preference()).isEqualTo(RouteDirectives.Preference.FASTEST);
    }

    @Test
    void valuesAreCaseInsensitiveAndTrimmed() {
        RouteDirectives d = RouteDirectives.parse("  Consistency ", "FASTEST", "  flex ", null);
        assertThat(d.mode()).isEqualTo(RouteDirectives.Mode.CONSISTENCY);
        assertThat(d.preference()).isEqualTo(RouteDirectives.Preference.FASTEST);
        assertThat(d.serviceTier()).isEqualTo("flex");
    }

    @Test
    void closedEnumsFailLoudly() {
        assertThatThrownBy(() -> RouteDirectives.parse("always", null, null, null))
                .isInstanceOf(InvalidRouteDirectiveException.class)
                .hasMessageContaining("X-Route-Mode").hasMessageContaining("always");
        assertThatThrownBy(() -> RouteDirectives.parse(null, "fastet", null, null))
                .isInstanceOf(InvalidRouteDirectiveException.class)
                .hasMessageContaining("X-Route-Preference").hasMessageContaining("fastet");
    }

    @Test
    void blankServiceTierIsAbsent() {
        assertThat(RouteDirectives.parse(null, null, "   ", null).serviceTier()).isNull();
    }
}
