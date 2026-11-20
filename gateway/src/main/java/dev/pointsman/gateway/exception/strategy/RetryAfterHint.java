package dev.pointsman.gateway.exception.strategy;

import org.springframework.http.HttpHeaders;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How long a rate-limiting provider asked us to wait, read from its response headers. A pure
 * function of (headers, now): no I/O, no clock read, no configuration - the ceiling is applied
 * where the cooldown is written, so this class reports the provider's ask verbatim.
 *
 * <h2>The signalling is not uniform, and the order here is the ruling</h2>
 * Established from the five configured vendors' documentation and, where a real response was
 * available, from the response (2026-09-01):
 * <ul>
 *   <li><b>OpenAI</b>: {@code Retry-After} in whole seconds on a temporary rate limit ("the minimum
 *       number of seconds to wait"), plus {@code x-ratelimit-reset-requests} /
 *       {@code x-ratelimit-reset-tokens} as Go-style durations ({@code 1s}, {@code 6m0s}). Azure
 *       OpenAI adds {@code retry-after-ms}.</li>
 *   <li><b>Anthropic</b>: {@code retry-after} in seconds ("earlier retries will fail"), plus
 *       {@code anthropic-ratelimit-*-reset} as RFC 3339 instants on EVERY response (observed live:
 *       {@code anthropic-ratelimit-requests-reset: 2026-...Z} on a 200). Not sent with the spend-cap
 *       429, which is billing and is sniffed out before this class is consulted.</li>
 *   <li><b>Kimi (Moonshot)</b>: names {@code Retry-After} for {@code engine_overloaded_error} only;
 *       nothing promised for {@code rate_limit_reached_error}.</li>
 *   <li><b>xAI</b> and <b>DeepSeek</b>: document a bare 429 and no wait header at all.</li>
 * </ul>
 *
 * <p>So the order is: the explicit ask first ({@code Retry-After} as seconds or as an HTTP-date,
 * then {@code retry-after-ms}); then the EARLIEST of any reset headers present. Earliest, not
 * latest, because the two errors are not symmetric: a probe that arrives too early costs one
 * more 429 and re-learns the wait from that response, while a probe that arrives too late is
 * capacity idled for nothing, with no response to correct it. Nothing is read from the body:
 * no configured vendor puts a wait there, and a body is the one place a provider can say
 * anything, so a parser there is a guess dressed as a rule.
 *
 * <p>Absent, unparseable, zero or negative all answer {@link Optional#empty()}, which the
 * caller reads as "the provider said nothing" and falls back to the configured default - this
 * class adds information where information exists and never replaces the fallback.
 */
public final class RetryAfterHint {

    /** Go-style duration as OpenAI writes it: {@code 6m0s}, {@code 1s}, {@code 250ms}, {@code 1h2m3.5s}. */
    private static final Pattern GO_DURATION = Pattern.compile(
            "^(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+(?:\\.\\d+)?)s)?(?:(\\d+)ms)?$");

    /** The reset headers the configured vendors send, in no particular order - the earliest wins. */
    static final List<String> RESET_HEADERS = List.of(
            "x-ratelimit-reset-requests", "x-ratelimit-reset-tokens",
            "anthropic-ratelimit-requests-reset", "anthropic-ratelimit-tokens-reset",
            "anthropic-ratelimit-input-tokens-reset", "anthropic-ratelimit-output-tokens-reset",
            "x-ratelimit-reset");

    private RetryAfterHint() {
    }

    /**
     * The provider's ask, or empty when it gave none that parses to a positive wait.
     *
     * @param headers the 429 response's headers; null means no headers survived to this point
     * @param now     the instant the response was received - HTTP-dates and RFC 3339 resets are
     *                relative to it, and it is a parameter so the parse is a pure function
     */
    public static Optional<Duration> from(HttpHeaders headers, Instant now) {
        if (headers == null) {
            return Optional.empty();
        }
        Optional<Duration> explicit = explicitAsk(headers, now);
        if (explicit.isPresent()) {
            return explicit;
        }
        return earliestReset(headers, now);
    }

    private static Optional<Duration> explicitAsk(HttpHeaders headers, Instant now) {
        String retryAfter = first(headers, HttpHeaders.RETRY_AFTER);
        if (retryAfter != null) {
            Optional<Duration> seconds = wholeSeconds(retryAfter);
            if (seconds.isPresent()) {
                return seconds;
            }
            Optional<Duration> date = httpDate(retryAfter, now);
            if (date.isPresent()) {
                return date;
            }
        }
        String ms = first(headers, "retry-after-ms");
        if (ms != null) {
            try {
                return positive(Duration.ofMillis(Long.parseLong(ms.trim())));
            } catch (NumberFormatException ignored) {
                // fall through: an unparseable ms header is no ask at all
            }
        }
        return Optional.empty();
    }

    private static Optional<Duration> earliestReset(HttpHeaders headers, Instant now) {
        Duration earliest = null;
        for (String name : RESET_HEADERS) {
            String value = first(headers, name);
            if (value == null) {
                continue;
            }
            Optional<Duration> parsed = resetValue(value.trim(), now);
            if (parsed.isPresent() && (earliest == null || parsed.get().compareTo(earliest) < 0)) {
                earliest = parsed.get();
            }
        }
        return Optional.ofNullable(earliest);
    }

    /** A reset value is a Go duration (OpenAI), an RFC 3339 instant (Anthropic), or epoch seconds. */
    static Optional<Duration> resetValue(String value, Instant now) {
        Optional<Duration> go = goDuration(value);
        if (go.isPresent()) {
            return go;
        }
        try {
            Instant at = OffsetDateTime.parse(value).toInstant();
            return positive(Duration.between(now, at));
        } catch (DateTimeParseException ignored) {
            // not RFC 3339
        }
        try {
            long epochSeconds = Long.parseLong(value);
            // A bare number that is plausibly an epoch (after the year 2001) is an instant; a
            // small one is a count of seconds from now - the two readings never overlap in practice.
            Instant at = epochSeconds > 1_000_000_000L
                    ? Instant.ofEpochSecond(epochSeconds) : now.plusSeconds(epochSeconds);
            return positive(Duration.between(now, at));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    static Optional<Duration> goDuration(String value) {
        Matcher m = GO_DURATION.matcher(value);
        if (!m.matches() || value.isEmpty()) {
            return Optional.empty();
        }
        long millis = 0;
        if (m.group(1) != null) {
            millis += Long.parseLong(m.group(1)) * 3_600_000L;
        }
        if (m.group(2) != null) {
            millis += Long.parseLong(m.group(2)) * 60_000L;
        }
        if (m.group(3) != null) {
            millis += Math.round(Double.parseDouble(m.group(3)) * 1000.0);
        }
        if (m.group(4) != null) {
            millis += Long.parseLong(m.group(4));
        }
        return positive(Duration.ofMillis(millis));
    }

    private static Optional<Duration> wholeSeconds(String value) {
        try {
            return positive(Duration.ofSeconds(Long.parseLong(value.trim())));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<Duration> httpDate(String value, Instant now) {
        try {
            ZonedDateTime at = ZonedDateTime.parse(value.trim(),
                    DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.US));
            return positive(Duration.between(now, at.toInstant()));
        } catch (DateTimeParseException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<Duration> positive(Duration d) {
        return d.isZero() || d.isNegative() ? Optional.empty() : Optional.of(d);
    }

    private static String first(HttpHeaders headers, String name) {
        List<String> values = headers.get(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        String v = values.get(0);
        return v == null || v.isBlank() ? null : v;
    }
}
