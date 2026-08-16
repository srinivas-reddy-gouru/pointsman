package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.tenancy.AdminException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The write-time half of {@link dev.pointsman.gateway.ratelimit.LimitEnforcementBootCheck}: a limit
 * write is REFUSED while the shared counter store is disabled.
 *
 * <p>The boot check can only read the engine-global ceilings, because per-level limits are
 * created at runtime through the admin API. This guard closes that half at the only place a
 * per-level limit can come to exist: a write that stores a number nothing will enforce would be
 * a control that lies to the operator who set it, so the write refuses and names the setting.
 *
 * <p>What is deliberately NOT guarded: clearing (an all-null spec removes configuration - always
 * legal, it is how an operator remedies the refusal), rule DELETION (same), and rotation's
 * rule-copy (it preserves rules that already exist; refusing it would damage a rotation instead
 * of preventing a lie).
 */
@Component
public class LimitWriteGuard {

    static final String SETTING = "pointsman.redis.enabled";

    private final boolean counterStoreEnabled;

    // The property is read directly, not via RedisProperties: that bean only exists when the
    // store is ENABLED, and this guard must exist precisely when it is not.
    @Autowired
    public LimitWriteGuard(@Value("${" + SETTING + ":true}") boolean counterStoreEnabled) {
        this.counterStoreEnabled = counterStoreEnabled;
    }

    /** For unit-style tests that construct the admin service directly: a guard whose store is on. */
    public static LimitWriteGuard enforcerPresent() {
        return new LimitWriteGuard(true);
    }

    /** Refuses a spec write that CONFIGURES anything; an all-null (clearing) spec passes. */
    public void requireStoreToWrite(IdentityAdminService.LimitSpec spec) {
        if (spec == null) {
            return;
        }
        if (spec.rpm() == null && spec.tpm() == null && spec.budget() == null
                && spec.concurrency() == null) {
            return;
        }
        requireStore();
    }

    /** Refuses unconditionally when the store is off - for writes that always configure (a rule). */
    public void requireStore() {
        if (counterStoreEnabled) {
            return;
        }
        throw AdminException.conflict("the shared counter store is disabled (" + SETTING
                + "=false), so nothing can enforce this limit - the write is refused rather than "
                + "stored as a control that lies. Set " + SETTING + "=true and retry, or leave the "
                + "limit unset. (Engine-global ceilings get the same treatment at startup.)");
    }
}
