package dev.pointsman.gateway.core.limit;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * THE PLATFORM CEILING BECOMES A RULE - synthesized from configuration when the snapshot of
 * rules is assembled, NEVER written as rows. The reason is a question this arc already answered
 * the hard way: "absence produces no rule" was pinned twice in the projection, and a boot sync
 * would make a configuration file the source of that same question - a sync that forgets to
 * delete on absence leaves a phantom ceiling enforcing a number nobody configured. Synthesis
 * makes existence track configuration BY CONSTRUCTION: there is nothing to forget and no second
 * source of truth, and faithfulness is a pure function of the properties, checkable right here.
 *
 * <h2>The window mapping, which is exact</h2>
 * Requests and tokens map to a ROLLING ONE-MINUTE window - the projection's own mapping for
 * those metrics. The budget ceiling at its default window of ONE DAY maps to a CALENDAR DAY
 * anchored at midnight UTC: exact rather than approximate, because the calendar work MEASURED
 * that the engine's epoch-aligned tumbling day IS that window - boundaries identical, no
 * behaviour change at the flip. A budget window that is not a day has no faithful rule form
 * (sub-day calendar windows are rejected; a rolling window of that length diverges from a
 * tumbling one), so it REFUSES AT BOOT, naming the property - a ceiling whose meaning would
 * silently shift is worse than a startup error asking the operator to say what they mean.
 *
 * <p>The global CONCURRENCY ceiling is deliberately absent: concurrency stays with the engine's
 * columns by the keying arc's ruling - it is a gauge of the present, not a count over a window,
 * and no rule form exists for it.
 *
 * <p>The synthesized rules count by scope, and that scope is {@link #PLATFORM_SCOPE}: a FIXED
 * identifier, one counter for the whole gateway, the same counter regardless of which tenant
 * the request came from.
 */
public final class PlatformCeiling {

    /** The fixed scope identity every synthesized ceiling counts by - one counter, gateway-wide. */
    public static final UUID PLATFORM_SCOPE =
            UUID.nameUUIDFromBytes("illg:platform".getBytes(StandardCharsets.UTF_8));

    /** The one budget window with a faithful rule form (see the class doc). */
    static final long DAY_MILLIS = 86_400_000L;

    private PlatformCeiling() {
    }

    /**
     * The configured ceilings as rules - empty when nothing is configured, one rule per
     * configured ceiling, and NOTHING ELSE. Null or non-positive means not configured (the
     * engine's own reading of these properties).
     *
     * @throws IllegalStateException when a budget ceiling is configured under a budget window
     *                               that is not a day - the unfaithful mapping, refused loudly
     */
    public static List<LimitRule> rulesFrom(Long globalRpm, Long globalTpm,
                                            Long globalBudgetMicros, long budgetWindowMillis) {
        List<LimitRule> rules = new ArrayList<>(3);
        if (configured(globalRpm)) {
            rules.add(rule("rpm", LimitAmount.REQUESTS, BigDecimal.valueOf(globalRpm),
                    rollingMinute()));
        }
        if (configured(globalTpm)) {
            rules.add(rule("tpm", LimitAmount.TOKENS, BigDecimal.valueOf(globalTpm),
                    rollingMinute()));
        }
        if (configured(globalBudgetMicros)) {
            if (budgetWindowMillis != DAY_MILLIS) {
                throw new IllegalStateException(
                        "Refusing to start: pointsman.ratelimit.global-budget-micros is configured, but "
                                + "pointsman.ratelimit.budget-window-millis=" + budgetWindowMillis
                                + " is not a day (" + DAY_MILLIS + "), and a non-day budget window "
                                + "has no faithful rule form - sub-day calendar windows are "
                                + "rejected, and a rolling window of that length diverges from a "
                                + "tumbling one. Set the window to a day, or remove the global "
                                + "budget ceiling. A ceiling whose meaning would silently shift is "
                                + "worse than this error.");
            }
            rules.add(rule("budget", LimitAmount.COST,
                    BigDecimal.valueOf(globalBudgetMicros).movePointLeft(6),   // micros -> units, exact
                    calendarDayUtcMidnight()));
        }
        return List.copyOf(rules);
    }

    private static boolean configured(Long value) {
        return value != null && value > 0;
    }

    private static LimitRule rule(String metric, LimitAmount amount, BigDecimal budget,
                                  LimitWindow window) {
        return new LimitRule(
                UUID.nameUUIDFromBytes(("illg:platform:" + metric).getBytes(StandardCharsets.UTF_8)),
                PLATFORM_SCOPE, Map.of(), List.of(),   // empty count_by -> counts by the rule's own scope
                amount, budget, window, LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    private static LimitWindow rollingMinute() {
        return new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null);
    }

    private static LimitWindow calendarDayUtcMidnight() {
        return new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.DAY,
                new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, null));
    }
}
