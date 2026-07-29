package io.illg.gateway.core.shadow;

import io.illg.gateway.core.authz.Authz;
import io.illg.gateway.core.grant.Grant;
import io.illg.gateway.core.grant.Role;
import io.illg.gateway.core.principal.PrincipalRef;
import io.illg.gateway.core.scope.ScopePath;
import io.illg.gateway.core.store.CoreStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The shadow authorization comparator. Called from the old model's gates AFTER they decide;
 * computes the new model's answer for the same question and compares. The old check has
 * already decided by the time this runs - nothing here can change a response.
 *
 * <p>The required-role mapping the call sites use is itself a HYPOTHESIS, recorded here:
 * requireVisible compares against VIEWER, requireUse against DEVELOPER, requireManage against
 * ADMIN, and the old global-admin fast path needs no special case because the projection put
 * OWNER at the root, which is on every path. A disagreement indicts one of these mappings or
 * one of V25's, and is characterised rather than fixed.
 *
 * <p>Old-world identifiers are bridged by recomputing V25's derivation (md5 of a seed string,
 * taken as the UUID bytes - identical to Postgres CAST(md5(...) AS uuid)): principals reuse
 * the account id, org scopes derive from 'scope:org:<id>', workspace scopes from
 * 'scope:app:<id>'.
 *
 * <p>Every exception is swallowed HERE, and call sites wrap again (the double wall). A flag
 * (illg.shadow.authz.enabled, default true) turns the whole thing off without a deployment.
 * Agreements are counted, never logged individually; disagreements get one structured WARN
 * carrying gate, principal, scope, required role, and both answers. A summary line is logged
 * once at shutdown, which is what makes the estate's own run readable as an experiment.
 */
@Component
public class ShadowAuthz {

    private static final Logger log = LoggerFactory.getLogger(ShadowAuthz.class);

    public enum Outcome { AGREE, DISAGREE, NOT_COMPARABLE, ERROR }

    /** Which old-world table the target id lives in - decides the scope-id derivation. */
    public enum TargetKind { ORG, WORKSPACE }

    private final CoreStore store;
    private final boolean enabled;
    private final Counter agree;
    private final Counter disagree;
    private final Counter notComparable;
    private final Counter error;
    private final AtomicLong agreeCount = new AtomicLong();
    private final AtomicLong disagreeCount = new AtomicLong();
    private final AtomicLong notComparableCount = new AtomicLong();
    private final AtomicLong errorCount = new AtomicLong();

    public ShadowAuthz(CoreStore store, MeterRegistry meters,
                       @Value("${illg.shadow.authz.enabled:true}") boolean enabled) {
        this.store = store;
        this.enabled = enabled;
        this.agree = meters.counter("illg.shadow.authz.comparisons", "outcome", "agree");
        this.disagree = meters.counter("illg.shadow.authz.comparisons", "outcome", "disagree");
        this.notComparable = meters.counter("illg.shadow.authz.comparisons", "outcome", "not_comparable");
        this.error = meters.counter("illg.shadow.authz.comparisons", "outcome", "error");
    }

    /**
     * Compare the old model's already-made decision with the new model's answer. NEVER throws:
     * every failure inside is swallowed and counted as ERROR. Returns the outcome for tests;
     * production call sites ignore the return value.
     */
    public Outcome compare(String gate, UUID accountId, TargetKind targetKind, UUID targetId,
                           Role required, boolean oldAllowed) {
        if (!enabled) {
            return Outcome.NOT_COMPARABLE;
        }
        try {
            Optional<PrincipalRef> principal = store.findPrincipal(accountId);
            if (principal.isEmpty()) {
                notComparable.increment();
                notComparableCount.incrementAndGet();
                return Outcome.NOT_COMPARABLE;
            }
            UUID scopeId = deriveScopeId(targetKind, targetId);
            Optional<ScopePath> path = store.loadPath(scopeId);
            if (path.isEmpty()) {
                notComparable.increment();
                notComparableCount.incrementAndGet();
                return Outcome.NOT_COMPARABLE;
            }
            Instant at = now();
            List<Grant> grants = store.aliveGrantsFor(accountId, at);
            boolean newAllowed = Authz.allow(principal.get(), grants, path.get(), required, at);
            if (newAllowed == oldAllowed) {
                agree.increment();
                agreeCount.incrementAndGet();
                return Outcome.AGREE;
            }
            disagree.increment();
            disagreeCount.incrementAndGet();
            log.warn("shadow authz DISAGREE gate={} principal={} scope={} required={} old={} new={}",
                    gate, accountId, scopeId, required, oldAllowed, newAllowed);
            return Outcome.DISAGREE;
        } catch (Throwable t) {
            // the absolute property: the shadow can never affect a request
            error.increment();
            errorCount.incrementAndGet();
            return Outcome.ERROR;
        }
    }

    /** V25's derivation, recomputed: md5 hex of the seed, taken directly as the UUID bytes. */
    static UUID deriveScopeId(TargetKind kind, UUID sourceId) {
        String seed = (kind == TargetKind.ORG ? "scope:org:" : "scope:app:") + sourceId;
        try {
            byte[] digest = MessageDigest.getInstance("MD5")
                    .digest(seed.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buf = ByteBuffer.wrap(digest);
            return new UUID(buf.getLong(), buf.getLong());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }

    /** Overridable seam for tests; production reads the wall clock once per comparison. */
    protected Instant now() {
        return Instant.now();
    }

    /** The estate's own run, readable as an experiment: one summary line at context close. */
    @PreDestroy
    void logTallies() {
        log.info("shadow authz tallies: agree={} disagree={} not_comparable={} error={}",
                agreeCount.get(), disagreeCount.get(), notComparableCount.get(), errorCount.get());
    }
}
