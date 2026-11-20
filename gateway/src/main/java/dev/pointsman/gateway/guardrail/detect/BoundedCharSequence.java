package dev.pointsman.gateway.guardrail.detect;

/**
 * A {@link CharSequence} view that throws after a bounded number of {@link #charAt} accesses — the
 * standard Java defence against catastrophic regex backtracking (ReDoS) on operator-supplied patterns.
 * A runaway match touches {@code charAt} exponentially, so it trips the budget and aborts instead of
 * hanging the request thread. The caller treats the {@link ReDoSAbortedException} as "no decision"
 * (fail-open).
 *
 * <pre>{@code
 *   var seq = new BoundedCharSequence(text, 5_000_000);
 *   pattern.matcher(seq).find();  // throws ReDoSAbortedException instead of looping forever
 * }</pre>
 */
public final class BoundedCharSequence implements CharSequence {

    /** Thrown when a regex match exceeds the access budget (probable ReDoS). */
    public static final class ReDoSAbortedException extends RuntimeException {
        ReDoSAbortedException(long budget) {
            super("regex match aborted after " + budget + " char accesses (possible ReDoS)");
        }
    }

    private final CharSequence delegate;
    private final long budget;
    private long accesses;

    public BoundedCharSequence(CharSequence delegate, long budget) {
        this.delegate = delegate;
        this.budget = budget;
    }

    @Override
    public char charAt(int index) {
        if (++accesses > budget) {
            throw new ReDoSAbortedException(budget);
        }
        return delegate.charAt(index);
    }

    @Override
    public int length() {
        return delegate.length();
    }

    @Override
    public CharSequence subSequence(int start, int end) {
        return new BoundedCharSequence(delegate.subSequence(start, end), budget);
    }

    @Override
    public String toString() {
        return delegate.toString();
    }
}
