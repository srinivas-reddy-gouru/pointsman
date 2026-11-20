package dev.pointsman.gateway.routing.jev;

import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The CLOSED vocabulary of Jev outcomes: every reason a request's classification ends the way it
 * does, and the one place the words live. Labels are what reach metrics tags, decision provenance
 * and the how-to; the enum is what code branches on. A tenant id, a prompt fragment, a remote
 * error string or a request id is never a reason, so the tag set stays bounded by construction.
 *
 * <p>The five categories separate populations that must never be divided into one another:
 * an intentional skip (the operator or the request shape excluded classification), an admission
 * refusal (this process's own bounds), a dependency failure (the classifier could not answer), a
 * valid abstention (it answered and policy declined) and a classification that was applied. The
 * sixth, {@link Category#SELECTION}, names outcomes the strategy decides without invoking the
 * classifier at all; they appear only in {@code pointsman.jev.decisions}, never in
 * {@code pointsman.jev.invocations}.
 */
public enum JevReason {

    // ── CLASSIFIED: a task label was applied to the ranking ────────────────────────────────
    CLASSIFIED("classified", Category.CLASSIFIED),
    /** A validated {@code X-Task-Type} hint stood in for the remote call. */
    HINT("hint", Category.CLASSIFIED),

    // ── SKIPPED: no call was made, by policy or by the request's shape ─────────────────────
    DISABLED("disabled", Category.SKIPPED),
    TENANT_NOT_ALLOWED("tenant_not_allowed", Category.SKIPPED),
    SINGLE_MODEL("single_model", Category.SKIPPED),
    INVALID_HINT("invalid_hint", Category.SKIPPED),
    NO_CONTEXT("no_context", Category.SKIPPED),
    UNSUPPORTED_CONTEXT("unsupported_context", Category.SKIPPED),
    /** The request declares tools; the task-v1 question carries no tool definitions, so a
     *  classification of the messages alone would read a partial conversation. Explicit, and
     *  distinct from an empty conversation ({@link #NO_CONTEXT}). */
    TOOLS_DECLARED("tools_declared", Category.SKIPPED),
    INPUT_LIMIT("input_limit", Category.SKIPPED),
    SERIALIZATION("serialization", Category.SKIPPED),

    // ── REFUSED: this process's own admission bounds ───────────────────────────────────────
    CAPACITY("capacity", Category.REFUSED),
    RATE_LIMIT("rate_limit", Category.REFUSED),
    CALL_LIMIT("call_limit", Category.REFUSED),
    CIRCUIT_OPEN("circuit_open", Category.REFUSED),

    // ── FAILED: the dependency did not answer usably ───────────────────────────────────────
    /** The whole-exchange deadline, whether the HTTP client or the waiting future raised it. */
    TIMEOUT("timeout", Category.FAILED),
    /** The connection was never established (connect timeout or refused). */
    CONNECT_FAILED("connect_failed", Category.FAILED),
    /** The request thread was interrupted while waiting; the flag is preserved. */
    INTERRUPTED("interrupted", Category.FAILED),
    UPSTREAM_RATE_LIMIT("upstream_rate_limit", Category.FAILED),
    UPSTREAM_OVERLOADED("upstream_overloaded", Category.FAILED),
    UPSTREAM_AUTH("upstream_auth", Category.FAILED),
    UPSTREAM_INVALID_REQUEST("upstream_invalid_request", Category.FAILED),
    UPSTREAM_ERROR("upstream_error", Category.FAILED),
    RESPONSE_LIMIT("response_limit", Category.FAILED),
    /** The body parsed but carried no valid usage; a call whose cost is unknown is never free. */
    INVALID_USAGE("invalid_usage", Category.FAILED),
    /** The body violated the pinned task-v1 contract (version, shape, distribution, confidence). */
    BAD_PROTOCOL("bad_protocol", Category.FAILED),
    /** Any other transport-level failure; the cause is never logged. */
    TRANSPORT_FAILED("transport_failed", Category.FAILED),

    // ── ABSTAINED: a valid answer that policy declines to act on ───────────────────────────
    UNKNOWN_TASK("unknown_task", Category.ABSTAINED),
    LOW_CONFIDENCE("low_confidence", Category.ABSTAINED),

    // ── SELECTION: decided by the strategy, with or without a classifier invocation ────────
    /** A CLASSIFIED task whose ranking named no eligible candidate; an invocation happened. */
    NO_TASK_MATCH("no_task_match", Category.SELECTION),
    /** A HINTED task whose ranking named no eligible candidate; NO invocation happened. Kept
     *  apart from {@link #NO_TASK_MATCH} because the telemetry-consistency alert reads decision
     *  reasons as evidence of classifier demand, and a hint is not demand ({@code hint_.*}). */
    HINT_NO_TASK_MATCH("hint_no_task_match", Category.SELECTION),
    SELECTION_ERROR("selection_error", Category.SELECTION),
    ASSESSMENT_FAILED("assessment_failed", Category.SELECTION);

    public enum Category {
        CLASSIFIED, SKIPPED, REFUSED, FAILED, ABSTAINED, SELECTION;

        /** The metric tag value. */
        public String label() { return name().toLowerCase(Locale.ROOT); }
    }

    private static final Map<String, JevReason> BY_LABEL = Stream.of(values())
            .collect(Collectors.toUnmodifiableMap(JevReason::label, r -> r));

    private final String label;
    private final Category category;

    JevReason(String label, Category category) {
        this.label = label;
        this.category = category;
    }

    /** The wire/tag spelling: lowercase snake, stable across releases. */
    public String label() { return label; }

    public Category category() { return category; }

    /** The reason for a label, or {@code null} when the label is not in the vocabulary. */
    public static JevReason fromLabel(String label) {
        return label == null ? null : BY_LABEL.get(label);
    }

    /** The HTTP status of a non-200 reply, mapped deliberately: 429 and 529/503 are capacity
     *  signals, 401/403 a credential problem, 400/422 a request this gateway built wrongly. */
    public static JevReason forUpstreamStatus(int status) {
        return switch (status) {
            case 429 -> UPSTREAM_RATE_LIMIT;
            case 503, 529 -> UPSTREAM_OVERLOADED;
            case 401, 403 -> UPSTREAM_AUTH;
            case 400, 422 -> UPSTREAM_INVALID_REQUEST;
            default -> UPSTREAM_ERROR;
        };
    }
}
