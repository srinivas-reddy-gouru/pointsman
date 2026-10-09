package dev.pointsman.gateway.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderErrorSummary;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.helpers.MessageFormatter;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The log-boundary backstop for invariant 5 on the error path: no logger - ours or a library's -
 * renders a provider failure's message.
 *
 * <p>The gateway's own log sites already log a {@link ProviderErrorSummary} instead of a provider
 * exception. Library sites cannot be edited: Resilience4j's breaker logs "recorded an exception as
 * failure" WITH the throwable at DEBUG, and a throwable renders every message in its cause chain,
 * which for a provider failure is the provider's error body ({@code "HTTP 500 - <body>"}). Changing
 * a level is not redaction, so this {@link TurboFilter} - consulted before any appender, the OTLP log
 * bridge included - DENIES any event whose arguments or throwable carry a provider failure and
 * re-emits it through the same logger, at the same level, on the same thread (so with the same MDC
 * correlation ids): the authored format, each throwable argument replaced by its summary, any other
 * argument that repeats provider text withheld, and the trailing throwable reduced to its summary.
 * Events without a provider failure pass untouched, stack traces included.
 *
 * <p>Cost on the hot path: one scan of the argument array for a {@code Throwable}; nothing more
 * unless one is found.
 */
public final class ProviderErrorLogGuard extends TurboFilter {

    private static final String FQCN = ProviderErrorLogGuard.class.getName();
    private static final Pattern SPRING_AI_BODY = Pattern.compile("^(?:HTTP )?[1-5]\\d{2} - (.+)$", Pattern.DOTALL);
    private static final Pattern BRACKETED_BODY = Pattern.compile("Body:\\[(.+)\\]\\s*$", Pattern.DOTALL);
    /** Provider text shorter than this is not used to withhold a sibling argument (too likely a false match). */
    private static final int MIN_FRAGMENT = 8;

    /** Stateless, so one per JVM; installed into the logger context by {@link Installer}. */
    private static final ProviderErrorLogGuard GUARD = new ProviderErrorLogGuard();

    private ProviderErrorLogGuard() {
        setName("pointsman-provider-error-log-guard");
    }

    /**
     * Idempotent. Re-run by every Spring context boot, because Boot's logging initialization resets
     * the logger context (dropping turbo filters) each time it runs - a test fork boots several.
     */
    public static synchronized void install() {
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) {
            return;   // not logback: nothing to guard here
        }
        if (context.getTurboFilterList().stream().noneMatch(f -> f instanceof ProviderErrorLogGuard)) {
            GUARD.setContext(context);
            GUARD.start();
            context.addTurboFilter(GUARD);
        }
    }

    /** Installs the guard as the application context starts. Never removed: it holds no state. */
    @Component
    static class Installer {
        Installer() {
            install();
        }
    }

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params,
                              Throwable t) {
        if (format == null || !isStarted()) {
            return FilterReply.NEUTRAL;   // an isEnabledFor() probe, or the guard is down
        }
        if (!(t != null && ProviderErrorSummary.carriesProviderError(t)) && !anyProviderThrowable(params)) {
            return FilterReply.NEUTRAL;
        }
        if (logger.isEnabledFor(level)) {
            reEmit(marker, logger, level, format, params, t);
        }
        return FilterReply.DENY;
    }

    private static boolean anyProviderThrowable(Object[] params) {
        if (params == null) {
            return false;
        }
        for (Object p : params) {
            if (p instanceof Throwable th && ProviderErrorSummary.carriesProviderError(th)) {
                return true;
            }
        }
        return false;
    }

    private static void reEmit(Marker marker, Logger logger, Level level, String format, Object[] params,
                               Throwable t) {
        Object[] args = params == null ? new Object[0] : params;
        Throwable trailing = t;
        if (trailing == null && args.length > 0 && args[args.length - 1] instanceof Throwable last) {
            // Logback's own rule: a trailing Throwable argument is the event's throwable.
            trailing = last;
            args = java.util.Arrays.copyOf(args, args.length - 1);
        }
        List<String> tainted = new ArrayList<>();
        if (trailing != null && ProviderErrorSummary.carriesProviderError(trailing)) {
            collectProviderText(trailing, tainted);
        }
        for (Object a : args) {
            if (a instanceof Throwable th && ProviderErrorSummary.carriesProviderError(th)) {
                collectProviderText(th, tainted);
            }
        }
        Object[] safe = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            safe[i] = sanitizeArg(args[i], tainted);
        }
        String message = MessageFormatter.basicArrayFormat(format, safe);
        Throwable keep = null;
        if (trailing != null) {
            if (ProviderErrorSummary.carriesProviderError(trailing)) {
                message = message + " [" + ProviderErrorSummary.of(trailing) + "]";
            } else {
                keep = trailing;   // a gateway-internal throwable keeps its stack trace
            }
        }
        logger.log(marker, FQCN, Level.toLocationAwareLoggerInteger(level), message, null, keep);
    }

    private static Object sanitizeArg(Object arg, List<String> tainted) {
        if (arg instanceof Throwable th) {
            return ProviderErrorSummary.carriesProviderError(th) ? ProviderErrorSummary.of(th) : th.toString();
        }
        if (arg == null || tainted.isEmpty()) {
            return arg;
        }
        String text = String.valueOf(arg);
        for (String fragment : tainted) {
            if (text.contains(fragment)) {
                return GatewayException.WITHHELD;
            }
        }
        return arg;
    }

    /** Every text in the chain that may be (or contain) a provider body: messages, extracted bodies. */
    private static void collectProviderText(Throwable failure, List<String> out) {
        Throwable c = failure;
        for (int depth = 0; c != null && depth < 12; depth++) {
            add(out, c.getMessage());
            if (c.getMessage() != null) {
                Matcher m = SPRING_AI_BODY.matcher(c.getMessage());
                if (m.find()) {
                    add(out, m.group(1));
                }
                m = BRACKETED_BODY.matcher(c.getMessage());
                if (m.find()) {
                    add(out, m.group(1));
                }
            }
            if (c instanceof RestClientResponseException r) {
                add(out, r.getResponseBodyAsString());
            }
            if (c instanceof WebClientResponseException w) {
                add(out, w.getResponseBodyAsString());
            }
            if (c.getCause() == c) {
                break;
            }
            c = c.getCause();
        }
    }

    private static void add(List<String> out, String text) {
        if (text != null && text.strip().length() >= MIN_FRAGMENT) {
            out.add(text.strip());
        }
    }
}
