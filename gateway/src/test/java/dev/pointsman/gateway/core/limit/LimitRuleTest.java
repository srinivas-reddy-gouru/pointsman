package dev.pointsman.gateway.core.limit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An invalid limit rule CANNOT EXIST - the {@code ScopePath} discipline applied to the limit
 * record: every constraint is enforced at construction, so a malformed rule is rejected where it
 * is made rather than caught wherever it is first used. Nothing reads these rules yet; what these
 * pins hold is the shape itself.
 */
class LimitRuleTest {

    private static final CalendarAnchor ANCHOR =
            new CalendarAnchor(ZoneId.of("Asia/Kolkata"), LocalTime.of(9, 0), 1);

    private static LimitWindow rolling() {
        return new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.DAY, null);
    }

    /** The helper's window since the cost-calendar guard: the fixture amount is COST, so its
     *  window must be a calendar one for every pin whose refusal is about something else. */
    private static LimitWindow calendar() {
        return new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH, ANCHOR);
    }

    private static LimitRule rule(BigDecimal budget, LimitWindow window,
                                  LimitAction action, Duration actionDuration) {
        return new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(LimitAttribute.MODEL, "gpt-4o"), List.of(LimitAttribute.PRINCIPAL),
                LimitAmount.COST, budget, window, action, LimitAttribute.SCOPE, actionDuration);
    }

    @Test
    @DisplayName("a fully-specified valid rule constructs - and its budget canonicalizes to the stored scale")
    void validRuleConstructs() {
        LimitRule rule = rule(new BigDecimal("300"),
                new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH, ANCHOR),
                LimitAction.BLOCK, Duration.ofHours(1));
        assertThat(rule.budget()).isEqualTo(new BigDecimal("300.000000"));
        assertThat(rule.appliesWhen()).containsEntry(LimitAttribute.MODEL, "gpt-4o");
    }

    @Test
    @DisplayName("empty applies_when and count_by are valid: all traffic, one shared counter")
    void emptyStructuresAreTheUnqualifiedRule() {
        assertThatCode(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("100"),
                rolling(), LimitAction.WARN, LimitAttribute.SCOPE, null))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a CALENDAR window without an anchor is rejected - no silent answer to WHEN it resets")
    void calendarWindowRequiresAnAnchor() {
        assertThatThrownBy(() -> new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("anchor");
    }

    @Test
    @DisplayName("a CALENDAR window below a day is rejected, at every sub-day unit - a wall-clock anchor has no meaning there")
    void calendarWindowBelowADayIsRejected() {
        for (LimitWindow.Unit subDay : List.of(LimitWindow.Unit.MINUTE, LimitWindow.Unit.HOUR)) {
            assertThatThrownBy(() -> new LimitWindow(LimitWindow.Kind.CALENDAR, 15, subDay, ANCHOR))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("day or longer");
        }
    }

    @Test
    @DisplayName("a CALENDAR window of a day or longer is accepted, through YEAR")
    void calendarWindowOfADayOrLongerIsAccepted() {
        for (LimitWindow.Unit unit : List.of(LimitWindow.Unit.DAY, LimitWindow.Unit.WEEK,
                LimitWindow.Unit.MONTH, LimitWindow.Unit.YEAR)) {
            assertThatCode(() -> new LimitWindow(LimitWindow.Kind.CALENDAR, 1, unit, ANCHOR))
                    .doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("a year-long window is valid, calendar and rolling - annual budget cycles exist in the field")
    void yearIsAValidLength() {
        assertThatCode(() -> new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.YEAR, ANCHOR))
                .doesNotThrowAnyException();
        assertThatCode(() -> new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.YEAR, null))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a ROLLING window with an anchor is rejected - one of the two is not what was meant")
    void rollingWindowRejectsAnAnchor() {
        assertThatThrownBy(() -> new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.DAY, ANCHOR))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ROLLING");
    }

    @Test
    @DisplayName("a non-positive budget is rejected; so is one finer than the stored precision")
    void budgetMustBePositiveAndStorable() {
        assertThatThrownBy(() -> rule(BigDecimal.ZERO, calendar(), LimitAction.BLOCK, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive");
        assertThatThrownBy(() -> rule(new BigDecimal("-5"), calendar(), LimitAction.BLOCK, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive");
        // 7 decimal places would round silently in NUMERIC(20,6) - a budget that stores as a
        // different number than was configured is a lie with decimals
        assertThatThrownBy(() -> rule(new BigDecimal("0.1234567"), calendar(), LimitAction.BLOCK, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("decimal");
        // 15 integer digits overflow the stored precision
        assertThatThrownBy(() -> rule(new BigDecimal("100000000000000"), calendar(), LimitAction.BLOCK, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("integer digits");
    }

    @Test
    @DisplayName("an action duration on WARN is rejected - warn is an event, it cannot persist")
    void durationOnWarnIsRejected() {
        assertThatThrownBy(() -> rule(new BigDecimal("10"), calendar(), LimitAction.WARN, Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot persist");
        // and every persisting action accepts one (DEGRADE with its required target; THROTTLE
        // on a REQUESTS rule, since throttle on cost is impossible in any window now)
        for (LimitAction persisting : List.of(LimitAction.BLOCK, LimitAction.HALT_SESSION)) {
            assertThatCode(() -> rule(new BigDecimal("10"), calendar(), persisting, Duration.ofMinutes(5)))
                    .doesNotThrowAnyException();
        }
        assertThatCode(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("10"),
                rolling(), LimitAction.THROTTLE, LimitAttribute.SCOPE, Duration.ofMinutes(5)))
                .doesNotThrowAnyException();
        assertThatCode(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("10"), rolling(),
                LimitAction.DEGRADE, LimitAttribute.SCOPE, Duration.ofMinutes(5), "m-economy"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a THROTTLE on a calendar cost rule is rejected - a budget has no refill until its boundary, so no honest delay derives")
    void throttleOnACalendarCostRuleIsRejected() {
        LimitWindow calendarMonth =
                new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH, ANCHOR);
        assertThatThrownBy(() -> rule(new BigDecimal("300"), calendarMonth, LimitAction.THROTTLE, null))
                .as("a block wearing a throttle's name - refused, never stored (same posture "
                        + "as a duration on WARN)")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("THROTTLE")
                .hasMessageContaining("calendar");
        // the same window takes a BLOCK, and a throttle takes a rolling rate rule - the
        // refusal is exactly the underivable combination
        assertThatCode(() -> rule(new BigDecimal("300"), calendarMonth, LimitAction.BLOCK, null))
                .doesNotThrowAnyException();
        assertThatCode(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(), Map.of(),
                List.of(), dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal("10"),
                rolling(), LimitAction.THROTTLE, LimitAttribute.SCOPE, null))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("degrade_to is REQUIRED for DEGRADE and REFUSED for every other action - the action-duration discipline")
    void degradeTargetRequiredForDegradeRefusedElsewhere() {
        // a degrade with nowhere to fall is not a rule
        assertThatThrownBy(() -> rule(new BigDecimal("10"), calendar(), LimitAction.DEGRADE, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires degrade_to");
        // a target on any other action would be stored and never honoured
        for (LimitAction other : List.of(LimitAction.WARN, LimitAction.THROTTLE,
                LimitAction.BLOCK, LimitAction.HALT_SESSION)) {
            assertThatThrownBy(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                    Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("10"),
                    rolling(), other, LimitAttribute.SCOPE, null, "m-economy"))
                    .as("degrade_to on %s", other)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("only meaningful on DEGRADE");
        }
        // a rule may not fall to the model it governs
        assertThatThrownBy(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(LimitAttribute.MODEL, "m-big"), List.of(), LimitAmount.REQUESTS,
                new BigDecimal("10"), rolling(), LimitAction.DEGRADE, LimitAttribute.SCOPE,
                null, "m-big"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("may not name the model it governs");
        // the well-formed degrade constructs
        assertThatCode(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(LimitAttribute.MODEL, "m-big"), List.of(), LimitAmount.REQUESTS,
                new BigDecimal("10"), rolling(), LimitAction.DEGRADE, LimitAttribute.SCOPE,
                null, "m-economy"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a HALT_SESSION rule without a duration is refused - an unbounded halt keyed to a caller-chosen identifier has no owner")
    void haltSessionRequiresADuration() {
        assertThatThrownBy(() -> rule(new BigDecimal("10"), calendar(), LimitAction.HALT_SESSION, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HALT_SESSION")
                .hasMessageContaining("action_duration");
        // with its duration it constructs (the persisting-actions loop above proves it too)
        assertThatCode(() -> rule(new BigDecimal("10"), calendar(), LimitAction.HALT_SESSION,
                Duration.ofMinutes(30)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("A BUDGET METERS A CALENDAR PERIOD: a cost rule with a rolling window is rejected for EVERY action, saying why")
    void costRequiresACalendarWindow() {
        // each action with its own required fields supplied, so ONLY the window is wrong -
        // except THROTTLE, refused on cost entirely under its own guard
        assertThatThrownBy(() -> rule(new BigDecimal("10"), rolling(), LimitAction.BLOCK, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("meters a calendar period")
                .hasMessageContaining("never tracked");
        assertThatThrownBy(() -> rule(new BigDecimal("10"), rolling(), LimitAction.WARN, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("meters a calendar period");
        assertThatThrownBy(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(), LimitAmount.COST, new BigDecimal("10"), rolling(),
                LimitAction.DEGRADE, LimitAttribute.SCOPE, null, "m-economy"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("meters a calendar period");
        assertThatThrownBy(() -> rule(new BigDecimal("10"), rolling(), LimitAction.HALT_SESSION,
                Duration.ofMinutes(10)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("meters a calendar period");
        assertThatThrownBy(() -> rule(new BigDecimal("10"), rolling(), LimitAction.THROTTLE, null))
                .as("throttle on cost is impossible in any window")
                .isInstanceOf(IllegalArgumentException.class);

        // calendar cost still constructs, and non-cost rolling rules are unaffected
        assertThatCode(() -> rule(new BigDecimal("10"), calendar(), LimitAction.BLOCK, null))
                .doesNotThrowAnyException();
        assertThatCode(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("10"),
                rolling(), LimitAction.BLOCK, LimitAttribute.SCOPE, null))
                .doesNotThrowAnyException();
    }

    // ── the rejections found while building, reported and pinned ──────────────

    @Test
    @DisplayName("found: a non-positive action duration is rejected - zero persistence is no persistence")
    void nonPositiveDurationIsRejected() {
        assertThatThrownBy(() -> rule(new BigDecimal("10"), calendar(), LimitAction.BLOCK, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive");
    }

    @Test
    @DisplayName("found: a duplicate count_by attribute is rejected - a doubled partition dimension is meaningless")
    void duplicateCountByIsRejected() {
        assertThatThrownBy(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(LimitAttribute.MODEL, LimitAttribute.MODEL),
                LimitAmount.REQUESTS, new BigDecimal("100"), rolling(),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("twice");
    }

    @Test
    @DisplayName("found: a blank applies_when value is rejected - a blank equality matches nothing, ever")
    void blankAppliesWhenValueIsRejected() {
        assertThatThrownBy(() -> new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(LimitAttribute.MODEL, "  "), List.of(),
                LimitAmount.REQUESTS, new BigDecimal("100"), rolling(),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("non-blank");
    }

    @Test
    @DisplayName("found: a non-positive window length is rejected, and an anchor day outside 1-31 is too")
    void windowLengthAndAnchorDayBounds() {
        assertThatThrownBy(() -> new LimitWindow(LimitWindow.Kind.ROLLING, 0, LimitWindow.Unit.DAY, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive");
        assertThatThrownBy(() -> new CalendarAnchor(ZoneId.of("UTC"), LocalTime.NOON, 32))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("1-31");
    }

    @Test
    @DisplayName("found: an anchor without a timezone or reset time refuses to start - no silent midnight")
    void anchorHalvesAreRequired() {
        assertThatThrownBy(() -> new CalendarAnchor(null, LocalTime.NOON, 1))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("timezone");
        assertThatThrownBy(() -> new CalendarAnchor(ZoneId.of("UTC"), null, 1))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("silent change");
    }

    @Test
    @DisplayName("the wire vocabulary is closed: an unknown attribute is rejected loudly at parse")
    void wireVocabularyIsClosed() {
        assertThat(LimitAttribute.fromWire("request_fingerprint"))
                .isEqualTo(LimitAttribute.REQUEST_FINGERPRINT);
        assertThatThrownBy(() -> LimitAttribute.fromWire("region"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not in the limit attribute vocabulary");
    }
}
