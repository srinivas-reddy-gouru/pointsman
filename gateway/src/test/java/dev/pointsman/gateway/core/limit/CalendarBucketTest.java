package dev.pointsman.gateway.core.limit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The bucket pins: for any instant, the period it falls in - stable inside the period, different
 * across the boundary, the boundary landing at the anchored wall-clock time IN THE ANCHORED ZONE
 * (the daylight-saving pin), and February clamping to its own last day in both kinds of year.
 */
class CalendarBucketTest {

    private static final ZoneId UTC = ZoneId.of("UTC");

    private static LimitWindow window(LimitWindow.Unit unit, ZoneId zone, LocalTime reset, Integer day) {
        return new LimitWindow(LimitWindow.Kind.CALENDAR, 1, unit, new CalendarAnchor(zone, reset, day));
    }

    private static String id(LimitWindow w, String instant) {
        return CalendarBucket.of(w, Instant.parse(instant)).id();
    }

    @Test
    @DisplayName("the identifier is stable within a period and changes at the boundary - daily, weekly, monthly, yearly")
    void identifierStableWithinAndDifferentAcross() {
        LimitWindow daily = window(LimitWindow.Unit.DAY, UTC, LocalTime.MIDNIGHT, null);
        assertThat(id(daily, "2026-08-15T00:00:00Z"))
                .isEqualTo(id(daily, "2026-08-15T23:59:59Z"))
                .isNotEqualTo(id(daily, "2026-08-14T23:59:59Z"));

        LimitWindow weekly = window(LimitWindow.Unit.WEEK, UTC, LocalTime.MIDNIGHT, 1);
        // 2026-08-17 is a Monday
        assertThat(id(weekly, "2026-08-17T00:00:00Z"))
                .isEqualTo(id(weekly, "2026-08-23T23:59:59Z"))
                .isNotEqualTo(id(weekly, "2026-08-16T23:59:59Z"));

        LimitWindow monthly = window(LimitWindow.Unit.MONTH, UTC, LocalTime.MIDNIGHT, 1);
        assertThat(id(monthly, "2026-08-01T00:00:00Z"))
                .isEqualTo(id(monthly, "2026-08-31T23:59:59Z"))
                .isNotEqualTo(id(monthly, "2026-07-31T23:59:59Z"));

        LimitWindow yearly = window(LimitWindow.Unit.YEAR, UTC, LocalTime.MIDNIGHT, 1);
        assertThat(id(yearly, "2026-01-01T00:00:00Z"))
                .isEqualTo(id(yearly, "2026-12-31T23:59:59Z"))
                .isNotEqualTo(id(yearly, "2025-12-31T23:59:59Z"));
    }

    @Test
    @DisplayName("the boundary lands at the anchored time IN THE ANCHORED ZONE - including across a daylight-saving change")
    void boundaryLandsAtTheAnchoredTimeInTheZone() {
        // nine in the morning, New York, monthly on the 1st: the reset INSTANT moves twice a year
        LimitWindow monthly = window(LimitWindow.Unit.MONTH,
                ZoneId.of("America/New_York"), LocalTime.of(9, 0), 1);

        // July: New York observes daylight saving (UTC-4), so 09:00 local is 13:00Z
        assertThat(CalendarBucket.of(monthly, Instant.parse("2026-07-15T00:00:00Z")).start())
                .isEqualTo(Instant.parse("2026-07-01T13:00:00Z"));
        // January: standard time (UTC-5), so 09:00 local is 14:00Z
        assertThat(CalendarBucket.of(monthly, Instant.parse("2026-01-15T00:00:00Z")).start())
                .isEqualTo(Instant.parse("2026-01-01T14:00:00Z"));

        // and the boundary is exact: one second before 09:00 local on the 1st is still last month
        assertThat(id(monthly, "2026-07-01T12:59:59Z"))
                .isNotEqualTo(id(monthly, "2026-07-01T13:00:00Z"));
    }

    @Test
    @DisplayName("a monthly reset on the 31st clamps to the last day of the month - February 29th in a leap year, the 28th in a common one")
    void monthEndClampsToTheLastDayOfFebruary() {
        LimitWindow monthly = window(LimitWindow.Unit.MONTH, UTC, LocalTime.MIDNIGHT, 31);

        // leap year: the period that began January 31st ends (= the next begins) February 29th
        CalendarBucket leap = CalendarBucket.of(monthly, Instant.parse("2024-02-15T00:00:00Z"));
        assertThat(leap.start()).isEqualTo(Instant.parse("2024-01-31T00:00:00Z"));
        assertThat(leap.end()).isEqualTo(Instant.parse("2024-02-29T00:00:00Z"));

        // common year: February 28th
        CalendarBucket common = CalendarBucket.of(monthly, Instant.parse("2026-02-15T00:00:00Z"));
        assertThat(common.start()).isEqualTo(Instant.parse("2026-01-31T00:00:00Z"));
        assertThat(common.end()).isEqualTo(Instant.parse("2026-02-28T00:00:00Z"));

        // and inside February the period is the one that began on the clamped day
        assertThat(CalendarBucket.of(monthly, Instant.parse("2024-03-15T00:00:00Z")).start())
                .isEqualTo(Instant.parse("2024-02-29T00:00:00Z"));
    }

    @Test
    @DisplayName("a period's end is the next period's start - no gap, no overlap, across a year boundary too")
    void periodsTile() {
        LimitWindow monthly = window(LimitWindow.Unit.MONTH, UTC, LocalTime.MIDNIGHT, 1);
        CalendarBucket december = CalendarBucket.of(monthly, Instant.parse("2026-12-15T00:00:00Z"));
        CalendarBucket january = CalendarBucket.of(monthly, december.end());
        assertThat(january.start()).isEqualTo(december.end());
        assertThat(january.id()).isNotEqualTo(december.id());
    }

    @Test
    @DisplayName("a ROLLING window has no buckets - rejected loudly, not silently bucketed")
    void rollingWindowIsRejected() {
        LimitWindow rolling = new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.DAY, null);
        assertThatThrownBy(() -> CalendarBucket.of(rolling, Instant.parse("2026-08-15T00:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CALENDAR");
    }
}
