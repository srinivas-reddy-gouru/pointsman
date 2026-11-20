package dev.pointsman.gateway.api;

import dev.pointsman.gateway.exception.InvalidRouteDirectiveException;
import dev.pointsman.gateway.identity.IdentityBundle;

import java.util.Locale;

/**
 * The caller's three contained routing signals (D-S9-1, RULED), parsed ONCE at intake
 * (V-14 binding) and threaded by value — no stage re-reads headers:
 *
 * <ul>
 *   <li>{@link Mode} — {@code X-Route-Mode: availability | consistency} (REQ-S9-03).
 *       Availability is the DEFAULT (D-S9-0): a failed model falls back cross-model within
 *       E(r). Consistency binds BOTH halves of the request: pre-attempt, advisory health state
 *       (cooldown, breaker) never substitutes a different model - the pinned model's candidates
 *       survive the health filter and the attempt is the probe - and a correctness filter
 *       (capability, budget) removing every pinned deployment refuses typed rather than
 *       substituting; post-failure, the ladder truncates after rung 1 (exact model or honest
 *       503). For a GROUP request the promise starts at the strategy's choice - there is no
 *       pinned model before it.</li>
 *   <li>{@link Preference} — {@code X-Route-Preference: fastest | cheapest | balanced}
 *       (REQ-S9-09). An ORDERING within E(r) — soft, never excludes, never widens.</li>
 *   <li>{@code serviceTier} — the OpenAI {@code service_tier} body param (REQ-S9-08):
 *       a PROCESSING tier forwarded to capable providers, never a routing input.</li>
 * </ul>
 *
 * <p>Precedence per signal: request header → per-key column (V12) → global default. Unknown
 * values are 400s ({@link InvalidRouteDirectiveException} — closed enums fail loudly). NOTE the
 * pre-existing, UNRELATED {@code X-Routing-Mode} header (smart-routing tier override): one
 * character apart by ruling; the two are parsed independently and must never be conflated
 * (V-14 hazard — pinned by test).
 */
public record RouteDirectives(Mode mode, Preference preference, String serviceTier) {

    public enum Mode {
        AVAILABILITY, CONSISTENCY;

        static Mode parse(String value) {
            if (value == null || value.isBlank()) {
                return null;
            }
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "availability" -> AVAILABILITY;
                case "consistency" -> CONSISTENCY;
                default -> throw InvalidRouteDirectiveException.mode(value);
            };
        }
    }

    public enum Preference {
        FASTEST, CHEAPEST, BALANCED;

        static Preference parse(String value) {
            if (value == null || value.isBlank()) {
                return null;
            }
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "fastest" -> FASTEST;
                case "cheapest" -> CHEAPEST;
                case "balanced" -> BALANCED;
                default -> throw InvalidRouteDirectiveException.preference(value);
            };
        }
    }

    /** The all-defaults directives (availability / balanced / no service tier). */
    public static final RouteDirectives DEFAULTS =
            new RouteDirectives(Mode.AVAILABILITY, Preference.BALANCED, null);

    /**
     * The one intake parse: header value wins, else the key's V12 column, else the global
     * default. Header typos 400 here — before any stage runs.
     */
    public static RouteDirectives parse(String modeHeader, String preferenceHeader,
                                        String serviceTier, IdentityBundle bundle) {
        Mode mode = Mode.parse(modeHeader);
        if (mode == null && bundle != null) {
            mode = Mode.parse(bundle.fallbackMode());   // stored values are pre-validated (V12 CHECK)
        }
        Preference preference = Preference.parse(preferenceHeader);
        if (preference == null && bundle != null) {
            preference = Preference.parse(bundle.routePreference());
        }
        return new RouteDirectives(
                mode == null ? Mode.AVAILABILITY : mode,
                preference == null ? Preference.BALANCED : preference,
                serviceTier == null || serviceTier.isBlank() ? null : serviceTier.trim());
    }

    public boolean consistency() {
        return mode == Mode.CONSISTENCY;
    }

    /** Non-default signals are echoed on the response (REQ-S10-01). */
    public boolean modeNonDefault() {
        return mode != Mode.AVAILABILITY;
    }

    public boolean preferenceNonDefault() {
        return preference != Preference.BALANCED;
    }
}
