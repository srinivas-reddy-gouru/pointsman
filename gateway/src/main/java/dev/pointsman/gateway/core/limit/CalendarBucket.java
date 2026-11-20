package dev.pointsman.gateway.core.limit;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.Objects;

/**
 * The period a given instant falls in, for a CALENDAR window: a stable identifier plus the
 * period's real boundaries. This is the window arithmetic {@link LimitWindow} defers to the
 * machinery that owns it - and every step of it is computed AGAINST THE ANCHOR'S ZONE, never a
 * fixed offset, because a monthly budget anchored at nine in the morning in a zone that observes
 * daylight saving has a reset instant that moves twice a year, and the anchor means the
 * wall-clock time.
 *
 * <p><b>The month-end rule: the anchored day clamps to the last day of the month.</b> The record
 * permits an anchor day up to thirty-one, and a monthly reset on the thirty-first has no
 * February - so February resets on the 29th in a leap year and the 28th in a common one, and
 * every month with the day resets on the day. (The usual answer in the field, pinned for both
 * Februaries.)
 *
 * <p><b>A YEAR window resets on the anchored day of January.</b> The anchor's day-of-period is
 * 1-31 and cannot name a day of the year; the natural reading of an annual cycle anchored on
 * "day 15" is January 15th, at the anchored time.
 *
 * <p><b>An absent day-of-period means the first day.</b> The record allows a null day for
 * windows shorter than a week; for WEEK and longer a null day reads as 1 (Monday / the 1st /
 * January 1st) rather than refusing, because the bucket computation runs beside live traffic
 * and the projection always writes the day it means.
 *
 * <p>A window longer than one unit groups consecutive periods by the unit's index (days since
 * the epoch, weeks of the epoch, months since year zero, the year itself), {@code floorDiv}'d by
 * the count - deterministic and phase-fixed, so every instant lands in exactly one group.
 *
 * @param id    stable within the period, different in the next one; embeds unit and period index
 * @param start the instant the period began (the anchored time, in the anchored zone)
 * @param end   the instant the next period begins
 */
public record CalendarBucket(String id, Instant start, Instant end) {

    public static CalendarBucket of(LimitWindow window, Instant at) {
        Objects.requireNonNull(window, "window");
        Objects.requireNonNull(at, "at");
        if (window.kind() != LimitWindow.Kind.CALENDAR) {
            throw new IllegalArgumentException(
                    "a bucket is a CALENDAR notion - a ROLLING window has no periods");
        }
        CalendarAnchor anchor = window.anchor();
        ZoneId zone = anchor.zone();
        LocalDate today = at.atZone(zone).toLocalDate();

        // the latest single-unit boundary date at or before the instant
        LocalDate candidate = boundaryDateIn(window, today);
        if (boundaryInstant(candidate, anchor, zone).isAfter(at)) {
            candidate = boundaryDateIn(window, stepBack(window.unit(), candidate));
        }

        // group consecutive periods when the window is longer than one unit
        long grouped = Math.floorDiv(indexOf(window.unit(), candidate), window.count());
        LocalDate startDate = dateOfIndex(window, grouped * window.count());
        LocalDate endDate = dateOfIndex(window, (grouped + 1) * window.count());

        return new CalendarBucket(
                Character.toLowerCase(window.unit().name().charAt(0)) + Long.toString(grouped),
                boundaryInstant(startDate, anchor, zone),
                boundaryInstant(endDate, anchor, zone));
    }

    /** The anchored wall-clock time on the given date, IN THE ZONE - ZonedDateTime.of resolves a
     *  daylight-saving gap or overlap by the zone's own rules, which is the point. */
    private static Instant boundaryInstant(LocalDate date, CalendarAnchor anchor, ZoneId zone) {
        return ZonedDateTime.of(date, anchor.resetTime(), zone).toInstant();
    }

    /** The unit's boundary date within the period holding {@code date}. */
    private static LocalDate boundaryDateIn(LimitWindow window, LocalDate date) {
        int day = window.anchor().dayOfPeriod() == null ? 1 : window.anchor().dayOfPeriod();
        return switch (window.unit()) {
            case DAY -> date;
            case WEEK -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.of(Math.min(day, 7))));
            case MONTH -> {
                LocalDate clamped = date.withDayOfMonth(Math.min(day, date.lengthOfMonth()));
                yield clamped.isAfter(date)
                        ? prevMonthClamped(date, day)
                        : clamped;
            }
            case YEAR -> {
                LocalDate jan = LocalDate.of(date.getYear(), 1, Math.min(day, 31));
                yield jan.isAfter(date) ? LocalDate.of(date.getYear() - 1, 1, Math.min(day, 31)) : jan;
            }
            default -> throw new IllegalArgumentException(
                    "unreachable: sub-day CALENDAR windows are rejected at construction");
        };
    }

    private static LocalDate stepBack(LimitWindow.Unit unit, LocalDate boundaryDate) {
        return switch (unit) {
            case DAY -> boundaryDate.minusDays(1);
            case WEEK -> boundaryDate.minusWeeks(1);
            case MONTH -> boundaryDate.minusMonths(1);
            case YEAR -> boundaryDate.minusYears(1);
            default -> throw new IllegalArgumentException("unreachable: sub-day");
        };
    }

    private static LocalDate prevMonthClamped(LocalDate date, int day) {
        LocalDate prev = date.withDayOfMonth(1).minusMonths(1);
        return prev.withDayOfMonth(Math.min(day, prev.lengthOfMonth()));
    }

    /** Consecutive periods map to consecutive indexes (a weekly boundary is always the same
     *  weekday, so its epoch-day advances by exactly seven per period). */
    private static long indexOf(LimitWindow.Unit unit, LocalDate boundaryDate) {
        return switch (unit) {
            case DAY -> boundaryDate.toEpochDay();
            case WEEK -> Math.floorDiv(boundaryDate.toEpochDay(), 7);
            case MONTH -> boundaryDate.getYear() * 12L + boundaryDate.getMonthValue() - 1;
            case YEAR -> boundaryDate.getYear();
            default -> throw new IllegalArgumentException("unreachable: sub-day");
        };
    }

    /** The boundary date of the period with the given unit index - the inverse of indexOf. */
    private static LocalDate dateOfIndex(LimitWindow window, long index) {
        int day = window.anchor().dayOfPeriod() == null ? 1 : window.anchor().dayOfPeriod();
        return switch (window.unit()) {
            case DAY -> LocalDate.ofEpochDay(index);
            case WEEK -> {
                // the date in epoch-week `index` whose weekday is the anchor's
                long base = index * 7;                                    // a Thursday (epoch day 0 was)
                int baseDow = (int) Math.floorMod(base + 3, 7) + 1;       // ISO 1=Monday
                yield LocalDate.ofEpochDay(base + Math.floorMod(Math.min(day, 7) - baseDow, 7));
            }
            case MONTH -> {
                LocalDate first = LocalDate.of((int) Math.floorDiv(index, 12),
                        (int) Math.floorMod(index, 12) + 1, 1);
                yield first.withDayOfMonth(Math.min(day, first.lengthOfMonth()));
            }
            case YEAR -> LocalDate.of((int) index, 1, Math.min(day, 31));
            default -> throw new IllegalArgumentException("unreachable: sub-day");
        };
    }
}
