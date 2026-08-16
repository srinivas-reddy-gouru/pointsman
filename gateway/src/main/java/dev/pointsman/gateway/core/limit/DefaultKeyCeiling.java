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
 * THE DEFAULT KEY'S LIMITS BECOME RULES - the {@link PlatformCeiling} treatment applied to the
 * other configuration-derived limits. The {@code pointsman.auth.default-key.*} caps govern the shared
 * anonymous consumer (keyless traffic when {@code require-virtual-key=false}); they come from
 * configuration rather than entity columns, so the projection never saw them and, until this,
 * only the flip's column fallback enforced them. Deleting the columns with that still true would
 * silently stop enforcing them - so they arrive at the deletion as rules, synthesized when the
 * rule set is assembled, NEVER stored: existence tracks configuration by construction, and
 * faithfulness is a pure function checked right here.
 *
 * <p><b>The mapping is the platform ceiling's, and for the same reasons.</b> Requests and tokens
 * map to a ROLLING ONE-MINUTE window (the projection's own mapping - the engine enforces these
 * per minute). The budget at the engine's default one-day window maps to a CALENDAR DAY anchored
 * at midnight UTC (the measured equivalence: the epoch-aligned tumbling day IS that window). A
 * budget under a non-day window has no faithful rule form and REFUSES STARTUP, naming the
 * property.
 *
 * <p>The rules count by {@link #DEFAULT_KEY_SCOPE}, a FIXED identity: the anonymous consumer is
 * ONE shared identity by design (the Kong pattern - all keyless traffic, one bundle, one
 * {@code key=anon} counter), so its rules are one counter each, exactly like the ceiling's.
 * {@code allowed-models} is deliberately absent here: it is an allow-policy, enforced by the
 * identity allow-set, not a limit - it has no counter and needs no rule.
 */
public final class DefaultKeyCeiling {

    /** The fixed identity the anonymous consumer's rules count by - one counter, like the key. */
    public static final UUID DEFAULT_KEY_SCOPE =
            UUID.nameUUIDFromBytes("illg:default-key".getBytes(StandardCharsets.UTF_8));

    private DefaultKeyCeiling() {
    }

    /**
     * The configured default-key limits as rules - empty when nothing is configured, one rule
     * per configured limit. Null or non-positive means not configured.
     *
     * @throws IllegalStateException when the budget is configured under a budget window that is
     *                               not a day - the unfaithful mapping, refused loudly
     */
    public static List<LimitRule> rulesFrom(Integer rpm, Integer tpm, BigDecimal budgetUsd,
                                            long budgetWindowMillis) {
        List<LimitRule> rules = new ArrayList<>(3);
        if (rpm != null && rpm > 0) {
            rules.add(rule("rpm", LimitAmount.REQUESTS, BigDecimal.valueOf(rpm), rollingMinute()));
        }
        if (tpm != null && tpm > 0) {
            rules.add(rule("tpm", LimitAmount.TOKENS, BigDecimal.valueOf(tpm), rollingMinute()));
        }
        if (budgetUsd != null && budgetUsd.signum() > 0) {
            if (budgetWindowMillis != PlatformCeiling.DAY_MILLIS) {
                throw new IllegalStateException(
                        "Refusing to start: pointsman.auth.default-key.budget-usd is configured, but "
                                + "pointsman.ratelimit.budget-window-millis=" + budgetWindowMillis
                                + " is not a day (" + PlatformCeiling.DAY_MILLIS + "), and a "
                                + "non-day budget window has no faithful rule form. Set the window "
                                + "to a day, or remove the default-key budget. A cap whose meaning "
                                + "would silently shift is worse than this error.");
            }
            rules.add(rule("budget", LimitAmount.COST, budgetUsd, calendarDayUtcMidnight()));
        }
        return List.copyOf(rules);
    }

    private static LimitRule rule(String metric, LimitAmount amount, BigDecimal budget,
                                  LimitWindow window) {
        return new LimitRule(
                UUID.nameUUIDFromBytes(("illg:default-key:" + metric).getBytes(StandardCharsets.UTF_8)),
                DEFAULT_KEY_SCOPE, Map.of(), List.of(),   // empty count_by -> counts by the fixed identity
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
