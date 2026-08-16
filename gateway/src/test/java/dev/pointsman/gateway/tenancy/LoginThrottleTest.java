package dev.pointsman.gateway.tenancy;

import com.github.benmanes.caffeine.cache.Ticker;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.core.AuthenticationException;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link LoginThrottle} window semantics on a fake {@link Ticker} — no sleeping. */
class LoginThrottleTest {

    private static final AuthenticationException BAD = new AuthenticationException("bad") { };

    private final AtomicLong nanos = new AtomicLong();
    private final LoginThrottle throttle = new LoginThrottle(3, 15, nanos::get);   // 3 attempts / 15 min

    private void fail(String user) {
        throttle.onFailure(new AuthenticationFailureBadCredentialsEvent(
                new UsernamePasswordAuthenticationToken(user, "wrong"), BAD));
    }

    private void succeed(String user) {
        throttle.onSuccess(new AuthenticationSuccessEvent(
                new UsernamePasswordAuthenticationToken(user, "right")));
    }

    @Test
    void locksAfterMaxFailuresWithinTheWindow() {
        fail("alice");
        fail("alice");
        assertThat(throttle.isLocked("alice")).isFalse();   // 2 < 3
        fail("alice");
        assertThat(throttle.isLocked("alice")).isTrue();    // 3rd failure → locked
        assertThat(throttle.isLocked("bob")).isFalse();     // per-username, not global
    }

    @Test
    void successBeforeTheThresholdResetsTheCounter() {
        fail("alice");
        fail("alice");
        succeed("alice");                                   // resets
        fail("alice");
        fail("alice");
        assertThat(throttle.isLocked("alice")).isFalse();   // 2 fresh failures, not 4 cumulative
    }

    @Test
    void theLockExpiresWithTheWindow() {
        fail("alice");
        nanos.addAndGet(TimeUnit.MINUTES.toNanos(5));       // later failures do NOT extend the window…
        fail("alice");
        fail("alice");
        assertThat(throttle.isLocked("alice")).isTrue();

        nanos.addAndGet(TimeUnit.MINUTES.toNanos(11));      // …so 16 min after the FIRST failure:
        assertThat(throttle.isLocked("alice")).isFalse();   // the window lapsed, the lock cleared
    }
}
