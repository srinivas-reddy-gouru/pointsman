package dev.pointsman.gateway.core.limit;

import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * Where a CALENDAR window resets (design.md 8.4). The timezone MUST be stored - Bangalore and
 * California do not agree on when a month begins - and the reset time is REQUIRED rather than
 * defaulted, because a silent midnight default is a silent change to when money resets ("a
 * malformed anchor should refuse to start").
 *
 * @param zone        the timezone the calendar is read in
 * @param resetTime   the time of day the window resets
 * @param dayOfPeriod which day the window resets on (1-31; day-of-week or day-of-month depending
 *                    on the window's unit), or null for windows shorter than a week
 */
public record CalendarAnchor(ZoneId zone, LocalTime resetTime, Integer dayOfPeriod) {

    public CalendarAnchor {
        Objects.requireNonNull(zone, "a calendar anchor must name its timezone");
        Objects.requireNonNull(resetTime, "a calendar anchor must name its reset time - "
                + "a defaulted midnight would be a silent change to when money resets");
        if (dayOfPeriod != null && (dayOfPeriod < 1 || dayOfPeriod > 31)) {
            throw new IllegalArgumentException(
                    "a calendar anchor's day must be 1-31, got " + dayOfPeriod);
        }
    }
}
