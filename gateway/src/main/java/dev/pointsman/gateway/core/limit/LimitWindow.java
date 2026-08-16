package dev.pointsman.gateway.core.limit;

import java.util.Objects;

/**
 * A limit rule's window: kind, length, and - for calendar windows only - an anchor.
 *
 * <p><b>Length is (count, unit), not a Duration, and that is a decision.</b> A calendar MONTH is
 * not a fixed number of seconds; a {@code Duration} could only hold "1 month" by deciding month
 * arithmetic now (30 days? this month's days?), silently, in a storage commit. Storing the unit
 * keeps the rule faithful to what was configured and defers the arithmetic to the window
 * machinery that owns it.
 *
 * <p>Rejected at construction rather than wherever first used (the {@code ScopePath} discipline):
 * a CALENDAR window without an anchor, a ROLLING window with one, a non-positive length, and a
 * CALENDAR window below a day - a calendar anchor is a wall-clock time, and a fifteen-minute
 * window has no meaningful one (the field agrees: Bifrost restricts calendar alignment to day,
 * week, month and year). Sub-day windows are ROLLING by construction.
 *
 * <p><b>Choosing a kind: rolling for short windows, calendar for long ones.</b> A true rolling
 * thirty-day window means remembering every request for thirty days so each expires
 * individually, which is expensive; a rolling minute is cheap because the history is small.
 * Not enforced - someone may genuinely want a rolling week and the cost is theirs to accept -
 * but recorded here, where a reader choosing a window will see it.
 *
 * <p><b>A rule created mid-period gets the whole period.</b> A budget of four thousand a month
 * created on the twentieth has four thousand for the remaining eleven days: the current bucket
 * is this month, and nothing prorates.
 *
 * @param kind   ROLLING (trailing period, never resets - abuse control) or CALENDAR (resets on
 *               the anchor - budgets; finance thinks in months and an invoice does not roll)
 * @param count  how many units long the window is
 * @param unit   the unit of length
 * @param anchor where a CALENDAR window resets; null for ROLLING
 */
public record LimitWindow(Kind kind, int count, Unit unit, CalendarAnchor anchor) {

    public enum Kind { ROLLING, CALENDAR }

    public enum Unit { MINUTE, HOUR, DAY, WEEK, MONTH, YEAR }

    public LimitWindow {
        Objects.requireNonNull(kind, "a window must have a kind");
        Objects.requireNonNull(unit, "a window must have a unit");
        if (count <= 0) {
            throw new IllegalArgumentException("a window's length must be positive, got " + count);
        }
        if (kind == Kind.CALENDAR && anchor == null) {
            throw new IllegalArgumentException(
                    "a CALENDAR window must carry an anchor - without one there is no answer to "
                            + "WHEN it resets, and a silent default is a silent change to a budget");
        }
        if (kind == Kind.ROLLING && anchor != null) {
            throw new IllegalArgumentException(
                    "a ROLLING window never resets, so an anchor on it is a contradiction - "
                            + "one of the two is not what the operator meant");
        }
        if (kind == Kind.CALENDAR && (unit == Unit.MINUTE || unit == Unit.HOUR)) {
            throw new IllegalArgumentException(
                    "a CALENDAR window must be a day or longer - a calendar anchor is a "
                            + "wall-clock time, and a " + unit + " window has no meaningful one; "
                            + "sub-day windows are ROLLING");
        }
    }
}
