package dev.pointsman.gateway.tenancy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Brute-force + bcrypt-CPU-DoS defense for control-plane logins: after {@code max-attempts} failed
 * attempts for a username within {@code window-minutes}, further attempts are rejected for the
 * <b>remainder of that window</b> — checked by {@link AdminUserDetailsService} <em>before</em> any
 * bcrypt verification runs, so a locked identity costs no CPU per attempt.
 *
 * <p>The window is fixed from the <b>first</b> failure (Caffeine {@link Expiry}: created at
 * window-length, never extended by later failures or reads), so a lock always clears
 * {@code window-minutes} after the burst began. Failures are recorded via
 * {@link AuthenticationFailureBadCredentialsEvent} (wrong password only — a locked or disabled
 * rejection does not extend the count); any {@link AuthenticationSuccessEvent} clears the counter.
 *
 * <p><b>Deliberately in-process and per-instance</b> (bounded Caffeine, no Redis — the H2 fast suite
 * and Redis-off deployments get it for free): with N gateway nodes an attacker gets N× the attempt
 * budget, which still bounds the aggregate rate; the counter is keyed by <b>username</b> so the lock
 * protects the account regardless of source IP.
 *
 * <p><b>Accepted trade-off — lockout-as-DoS:</b> username keying means a spammer who knows an admin
 * username can lock it out; the exposure is bounded to one window (15 min default) per node, and the
 * alternative is worse: IP-only keying fails outright against distributed attempts (each source gets a
 * fresh budget for the same account), which is the attack that actually matters. The client IP is
 * logged for diagnosis, never used for keying.
 */
@Component
public class LoginThrottle {

    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);

    private final int maxAttempts;
    private final long windowMinutes;
    private final Cache<String, AtomicInteger> failures;

    public LoginThrottle(int maxAttempts, long windowMinutes) {
        this(maxAttempts, windowMinutes, 100000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LoginThrottle(@Value("${pointsman.auth.login-throttle.max-attempts:10}") int maxAttempts,
                         @Value("${pointsman.auth.login-throttle.window-minutes:15}") long windowMinutes,
                         @Value("${pointsman.auth.login-throttle.max-entries:100000}") long maxEntries) {
        this(maxAttempts, windowMinutes, Ticker.systemTicker(), maxEntries);
    }

    /** Test seam: an injectable {@link Ticker} so window expiry is provable without sleeping. */
    LoginThrottle(int maxAttempts, long windowMinutes, Ticker ticker) {
        this(maxAttempts, windowMinutes, ticker, 100000);
    }

    LoginThrottle(int maxAttempts, long windowMinutes, Ticker ticker, long maxEntries) {
        if (maxEntries < 1) throw new IllegalArgumentException("pointsman.auth.login-throttle.max-entries must be positive");
        this.maxAttempts = maxAttempts;
        this.windowMinutes = windowMinutes;
        long windowNanos = TimeUnit.MINUTES.toNanos(windowMinutes);
        this.failures = Caffeine.newBuilder()
                .maximumSize(maxEntries)   // bounded: pathological username floods evict, never OOM
                .ticker(ticker)
                .expireAfter(new Expiry<String, AtomicInteger>() {
                    @Override
                    public long expireAfterCreate(String key, AtomicInteger value, long now) {
                        return windowNanos;                 // the window starts at the FIRST failure
                    }

                    @Override
                    public long expireAfterUpdate(String key, AtomicInteger value, long now, long current) {
                        return current;                     // later failures never extend the window
                    }

                    @Override
                    public long expireAfterRead(String key, AtomicInteger value, long now, long current) {
                        return current;
                    }
                })
                .build();
    }

    /** Whether this username is locked out (checked BEFORE bcrypt runs). */
    public boolean isLocked(String username) {
        AtomicInteger count = failures.getIfPresent(username);
        return count != null && count.get() >= maxAttempts;
    }

    @EventListener
    public void onFailure(AuthenticationFailureBadCredentialsEvent event) {
        String username = event.getAuthentication().getName();
        int count = failures.get(username, k -> new AtomicInteger()).incrementAndGet();
        if (count == maxAttempts) {
            log.warn("Admin login throttle ENGAGED for '{}' after {} failed attempts "
                    + "(locked for the remainder of the {}-minute window; source {})",
                    username, count, windowMinutes, clientIp());
        }
    }

    /** The caller's address when a request context is cheaply available — diagnosis only, not keying. */
    private static String clientIp() {
        try {
            var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes sra) {
                return sra.getRequest().getRemoteAddr();
            }
        } catch (RuntimeException ignored) {
            // no request context (async / non-web) — fine
        }
        return "unknown";
    }

    @EventListener
    public void onSuccess(AuthenticationSuccessEvent event) {
        failures.invalidate(event.getAuthentication().getName());
    }
}
