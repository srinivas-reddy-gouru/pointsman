package dev.pointsman.gateway.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import dev.pointsman.gateway.identity.IdentityBundle.Limits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Resolves a presented raw bearer key to its {@link IdentityBundle} via a two-tier, cache-aside lookup:
 * <b>L1</b> in-process Caffeine → <b>L2</b> Redis (cache instance) → <b>L3</b> Postgres (source of truth).
 * Most requests are served from L1 with zero network. Redis (L2) is optional: when it is absent the
 * resolver runs L1 + Postgres, so the auth path keeps working without Redis (and in the H2 test suite).
 *
 * <h2>D3 — authoritative-on-key (not derived-from-user)</h2>
 * {@link #buildBundle} fetches each parent's limits <b>by the id stored on the key</b>
 * ({@code key.getOrgId()/getAppId()/getUserId()}) — a flat fetch, no joins. It never reads the user row
 * to re-derive {@code org_id}/{@code app_id}. So a service-account key (only {@code app_id}/{@code org_id},
 * no user) goes through the identical path as a user key; the user level is simply {@link Limits#NONE}.
 * {@code IdentityAdminService} is responsible for chain consistency at write time.
 *
 * <h2>Parent status — fail closed</h2>
 * A bundle is {@code active} only if the key is usable AND every <em>present</em> parent is
 * {@link AccountStatus#ACTIVE}. A suspended parent — or a referenced parent whose row is missing — makes
 * the identity inactive, so suspending an org/app/user immediately stops its keys. (Deletion of a parent
 * with live keys is already blocked by the {@code ON DELETE RESTRICT} FKs; the missing-row check is a
 * defensive backstop.)
 *
 * <h2>Caching</h2>
 * L1 caches {@code Optional<IdentityBundle>} — an empty value is the <b>negative cache</b> (unknown key),
 * so a credential-stuffing flood is absorbed in-process without a Redis round-trip per bogus key; L2
 * mirrors it as {@code key:invalid:{sha}}. Caffeine's {@code get(key, loader)} computes once per key
 * (stampede-safe). Every TTL carries jitter so entries don't expire in synchronized waves. There is no
 * sliding TTL — staleness is bounded; instant propagation is the pub/sub path
 * ({@link IdentityInvalidator} / {@link IdentityInvalidationListener}).
 */
@Component
public class IdentityResolver {

    private static final Logger log = LoggerFactory.getLogger(IdentityResolver.class);

    private final ApiKeyRepository apiKeys;
    private final OrganizationRepository orgs;
    private final AppRepository apps;
    private final UserRepository users;
    private final dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccounts;   // the FOURTH parent (V34 enforcement)
    private final ApiKeyFactory keyFactory;
    private final AuthRedis redis;   // null when pointsman.redis.enabled=false → L1 + Postgres only
    private final dev.pointsman.gateway.core.store.CoreStore coreStore;   // null in slices that never see scopes
    private final ObjectMapper json;

    private final long l1PosTtlMs;
    private final long l1NegTtlMs;
    private final long l2MetaTtlSec;
    private final long l2InvalidTtlSec;
    private final double jitterPct;
    private final java.time.Clock clock;

    private final Cache<String, Optional<IdentityBundle>> l1;

    /** The no-Clock shape every hand-built test resolver uses; production wires the Clock bean. */
    public IdentityResolver(
            ApiKeyRepository apiKeys, OrganizationRepository orgs, AppRepository apps, UserRepository users,
            dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccounts,
            ApiKeyFactory keyFactory, Optional<AuthRedis> redis, ObjectMapper json,
            dev.pointsman.gateway.core.store.CoreStore coreStore,
            long l1MaxSize, long l1TtlSeconds, long l1NegTtlSeconds, long l2MetaTtlSec,
            long l2InvalidTtlSec, double jitterPct) {
        this(apiKeys, orgs, apps, users, adminAccounts, keyFactory, redis, json, coreStore,
                java.time.Clock.systemUTC(), l1MaxSize, l1TtlSeconds, l1NegTtlSeconds, l2MetaTtlSec,
                l2InvalidTtlSec, jitterPct);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public IdentityResolver(
            ApiKeyRepository apiKeys, OrganizationRepository orgs, AppRepository apps, UserRepository users,
            dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccounts,
            ApiKeyFactory keyFactory, Optional<AuthRedis> redis, ObjectMapper json,
            dev.pointsman.gateway.core.store.CoreStore coreStore,
            // G09: the clock the bundle's expiry is judged against, and that bounds each cache
            // entry's TTL by the nearest deadline. ClockConfig's bean; a TestClock in tests.
            java.time.Clock clock,
            @Value("${pointsman.identity.l1-max-size:50000}") long l1MaxSize,
            @Value("${pointsman.identity.l1-ttl-seconds:10}") long l1TtlSeconds,
            @Value("${pointsman.identity.l1-negative-ttl-seconds:3}") long l1NegTtlSeconds,
            @Value("${pointsman.identity.l2-meta-ttl-seconds:60}") long l2MetaTtlSec,
            @Value("${pointsman.identity.l2-invalid-ttl-seconds:5}") long l2InvalidTtlSec,
            @Value("${pointsman.identity.ttl-jitter-pct:0.2}") double jitterPct) {
        this.clock = clock;
        this.apiKeys = apiKeys;
        this.orgs = orgs;
        this.apps = apps;
        this.users = users;
        this.adminAccounts = adminAccounts;
        this.keyFactory = keyFactory;
        this.redis = redis.orElse(null);
        this.coreStore = coreStore;
        this.json = json;
        this.l1PosTtlMs = l1TtlSeconds * 1000;
        this.l1NegTtlMs = l1NegTtlSeconds * 1000;
        this.l2MetaTtlSec = l2MetaTtlSec;
        this.l2InvalidTtlSec = l2InvalidTtlSec;
        this.jitterPct = jitterPct;

        this.l1 = Caffeine.newBuilder()
                .maximumSize(l1MaxSize)
                .expireAfter(new Expiry<String, Optional<IdentityBundle>>() {
                    @Override
                    public long expireAfterCreate(String key, Optional<IdentityBundle> value, long now) {
                        return boundedByDeadline(jitterNanos(value.isPresent() ? l1PosTtlMs : l1NegTtlMs), value);
                    }

                    @Override
                    public long expireAfterUpdate(String key, Optional<IdentityBundle> value, long now,
                                                  long currentDuration) {
                        return boundedByDeadline(jitterNanos(value.isPresent() ? l1PosTtlMs : l1NegTtlMs), value);
                    }

                    @Override
                    public long expireAfterRead(String key, Optional<IdentityBundle> value, long now,
                                                long currentDuration) {
                        return currentDuration;   // no sliding TTL — bounded staleness
                    }
                })
                .build();

        log.info("IdentityResolver: L1 maxSize={} ttl={}s(neg {}s) | L2 {} meta={}s invalid={}s | jitter={}%",
                l1MaxSize, l1TtlSeconds, l1NegTtlSeconds,
                this.redis != null ? "redis" : "DISABLED", l2MetaTtlSec, l2InvalidTtlSec, (int) (jitterPct * 100));
    }

    /**
     * Resolves a presented raw bearer key to its identity bundle, or empty if the key is unknown.
     * The returned bundle may be {@link IdentityBundle#active() inactive} (revoked / expired / suspended
     * parent) — the caller rejects on that; an empty result is an unknown key.
     */
    public Optional<IdentityBundle> resolve(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return Optional.empty();
        }
        String sha = keyFactory.hash(rawKey.trim());
        return l1.get(sha, this::load);   // computed once per key under contention (stampede-safe)
    }

    /** Drops a key's L1 entry. Called by {@link IdentityInvalidationListener} on every instance. */
    public void evictLocal(String keyHash) {
        l1.invalidate(keyHash);
    }

    // ── L1 miss → L2 → L3 ───────────────────────────────────────────────────────

    private Optional<IdentityBundle> load(String sha) {
        if (redis != null) {
            if (redis.get(IdentityCacheKeys.INVALID_PREFIX + sha).isPresent()) {
                return Optional.empty();   // L2 negative hit
            }
            Optional<String> metaJson = redis.get(IdentityCacheKeys.META_PREFIX + sha);
            if (metaJson.isPresent()) {
                IdentityBundle cached = fromJson(metaJson.get());
                if (cached != null) {
                    return Optional.of(cached);   // L2 positive hit
                }
            }
        }
        return loadFromDb(sha);
    }

    private Optional<IdentityBundle> loadFromDb(String sha) {
        // Contract: a Postgres error here (or in buildBundle's parent fetches) PROPAGATES as an exception
        // — never caught, never negative-cached, never converted to empty. Caffeine does not cache a
        // loader exception, so a transient DB blip neither poisons L1 with a negative entry (which would
        // reject a valid key for the whole negative-TTL window) nor surfaces as "unknown key" (which would
        // 401 every valid customer). Only a genuine empty result (no row) is negative-cached below. The
        // ApiKeyAuthFilter maps a propagated exception → 503 (infra down), distinct from empty → 401.
        Optional<ApiKey> keyOpt = apiKeys.findByKeyHash(sha);
        if (keyOpt.isEmpty()) {
            if (redis != null) {
                redis.setEx(IdentityCacheKeys.INVALID_PREFIX + sha, "1", jitterSeconds(l2InvalidTtlSec));
            }
            return Optional.empty();   // also negative-cached in L1 (empty Optional)
        }
        IdentityBundle bundle = buildBundle(keyOpt.get());
        if (redis != null) {
            String js = toJson(bundle);
            if (js != null) {
                redis.setEx(IdentityCacheKeys.META_PREFIX + sha, js,
                        boundedByDeadline(jitterSeconds(l2MetaTtlSec), bundle.expiresAt()));
            }
        }
        return Optional.of(bundle);
    }

    // ── D3 bundle build ─────────────────────────────────────────────────────────

    /**
     * Builds the denormalized bundle by a <b>flat fetch from the key's own parent ids</b> (D3). Each
     * level is independent: a null parent id means that scope doesn't apply (its limits are
     * {@link Limits#NONE}); a non-null id is fetched directly.
     */
    IdentityBundle buildBundle(ApiKey key) {
        Organization org = key.getOrgId() == null ? null : orgs.findById(key.getOrgId()).orElse(null);
        App app = key.getAppId() == null ? null : apps.findById(key.getAppId()).orElse(null);
        User user = key.getUserId() == null ? null : users.findById(key.getUserId()).orElse(null);
        // V34 enforcement - the owner is the FOURTH fail-closed parent, fetched for PERSONAL keys
        // only: service and unclassified carry no owner, gain no fetch, and are untouched by any
        // account's state (which is exactly what makes UNCLASSIFIED enforce as service). Bounded,
        // not severed: this is a computed condition, so re-enabling the account restores the key,
        // and a deleted account row kills its keys with no code having fired.
        dev.pointsman.gateway.tenancy.AdminAccount owner =
                key.getKind() == KeyKind.PERSONAL && key.getOwnerAccountId() != null
                        ? adminAccounts.findById(key.getOwnerAccountId()).orElse(null) : null;

        boolean active = key.isActive(clock.instant())
                && parentOk(key.getOrgId(), org == null ? null : org.getStatus())
                && parentOk(key.getAppId(), app == null ? null : app.getStatus())
                && parentOk(key.getUserId(), user == null ? null : user.getStatus())
                && ownerOk(key, owner);

        return new IdentityBundle(
                key.getId(), active, key.getOrgId(), key.getAppId(), key.getUserId(),
                limitsOf(key.getConcurrencyLimit()),
                user == null ? Limits.NONE : limitsOf(user.getConcurrencyLimit()),
                app == null ? Limits.NONE : limitsOf(app.getConcurrencyLimit()),
                org == null ? Limits.NONE : limitsOf(org.getConcurrencyLimit()),
                // The scope chain (S2): an ABSENT parent is Inherit — the twin of Limits.NONE.
                org == null ? AllowPolicy.inherit()
                        : AllowPolicy.of(org.getAllowPolicy(), org.getAllowedModels()),
                app == null ? AllowPolicy.inherit()
                        : AllowPolicy.of(app.getAllowPolicy(), app.getAllowedModels()),
                user == null ? AllowPolicy.inherit()
                        : AllowPolicy.of(user.getAllowPolicy(), user.getAllowedModels()),
                AllowPolicy.of(key.getAllowPolicy(), key.getAllowedModels()),
                effectiveDefaultModel(key, org),
                key.getResolutionUnknownModel(), key.getResolutionOnDenied(),
                key.getSuccessorInheritsAllowlist(),
                key.getFallbackMode(), key.getRoutePreference(),
                // V36: only a ROTATION window warns - a user-set expiry has no forgotten deployment
                key.getRotatedTo() != null ? key.getExpiresAt() : null,
                // Arc D: the credential's stored scope (V26) rides the bundle so the flip can
                // load the REAL path; the entity is in hand, so this is free
                key.getScopeId(),
                // Arc D2: the path itself, resolved ONCE here so the flip costs zero queries
                // per request; failure/no-scope/unprojected all ride as null and degrade to
                // the derivation, counted at the consumer
                resolvePath(key),
                // G09: the deadline itself, judged on every authentication, not only here
                key.getExpiresAt(),
                // V65: the per-key omitted-model override (null = the global setting)
                key.getResolutionOmittedModel());
    }

    /**
     * V65: the default model a request with no model starts from - the key's own, else its tenant's (the organisation's),
     * else none. Written once: the bundle the request path reads and the admin read of a key's resolution both use it.
     */
    public static String effectiveDefaultModel(ApiKey key, Organization org) {
        if (key.getDefaultModel() != null && !key.getDefaultModel().isBlank()) {
            return key.getDefaultModel();
        }
        return org == null || org.getDefaultModel() == null || org.getDefaultModel().isBlank() ? null
                : org.getDefaultModel();
    }

    /**
     * G09: a cache entry never outlives the key it describes. The TTL is the configured, jittered
     * one OR the time left until the key's own expiry, whichever is nearer (never below one
     * second, so a key expiring this instant is still cached long enough for the refusal to be
     * cheap). A negative entry and a never-expiring key keep the configured TTL.
     */
    long boundedByDeadline(long ttlNanos, Optional<IdentityBundle> value) {
        if (value.isEmpty() || value.get().expiresAt() == null) {
            return ttlNanos;
        }
        // compared as Durations and only the winner converted: a conventional far-future
        // expiry (9999-12-31) is ~292 years past what a long of nanos holds, and an overflow
        // here would be thrown inside Caffeine's loader and read by the filter as a 503
        return boundedByDeadline(Duration.ofNanos(ttlNanos), value.get().expiresAt()).toNanos();
    }

    Duration boundedByDeadline(Duration ttl, Instant expiresAt) {
        if (expiresAt == null) {
            return ttl;
        }
        Duration untilDeadline = Duration.between(clock.instant(), expiresAt);
        Duration bounded = untilDeadline.compareTo(ttl) < 0 ? untilDeadline : ttl;
        return bounded.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : bounded;
    }

    /** The credential's resolved path (Arc D2): once per bundle build, null on any failure. */
    private dev.pointsman.gateway.core.scope.ScopePath resolvePath(ApiKey key) {
        if (coreStore == null || key.getScopeId() == null) {
            return null;
        }
        try {
            return coreStore.loadCredentialPath(key.getScopeId(), key.getAppId(), key.getOrgId())
                    .map(dev.pointsman.gateway.core.store.CoreStore.Sourced::path)
                    .orElse(null);
        } catch (RuntimeException e) {
            log.warn("credential path resolution failed for key {} (bundle rides without it): {}",
                    key.getId(), e.toString());
            return null;
        }
    }

    /** A referenced parent (non-null id) must exist and be ACTIVE; an absent (null id) parent is fine. */
    private static boolean parentOk(UUID id, AccountStatus statusOrNull) {
        if (id == null) {
            return true;                    // this scope does not apply to the key
        }
        if (statusOrNull == null) {
            return false;                   // referenced but row missing → fail closed (defensive)
        }
        return statusOrNull == AccountStatus.ACTIVE;   // suspended → fail closed
    }

    /**
     * The fourth parent's clause: a PERSONAL key's owner must exist and be enabled - a missing
     * row (account deleted, or a personal key that somehow lost its owner pointer) and a
     * disabled account fail closed alike. Non-personal kinds have no owner and no clause.
     */
    private static boolean ownerOk(ApiKey key, dev.pointsman.gateway.tenancy.AdminAccount owner) {
        if (key.getKind() != KeyKind.PERSONAL) {
            return true;
        }
        return owner != null && owner.isEnabled();
    }

    private static Limits limitsOf(Integer concurrency) {
        // SLIMMED since the columns retired: rpm/tpm/budget resolve as RULES in the engine;
        // the bundle carries only concurrency, the surviving column-backed gauge.
        return concurrency == null ? Limits.NONE : new Limits(concurrency);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private String toJson(IdentityBundle bundle) {
        try {
            return json.writeValueAsString(bundle);
        } catch (Exception e) {
            log.warn("IdentityBundle serialisation failed (skipping L2 write): {}", e.toString());
            return null;
        }
    }

    private IdentityBundle fromJson(String s) {
        try {
            return json.readValue(s, IdentityBundle.class);
        } catch (Exception e) {
            log.warn("IdentityBundle deserialisation failed (falling through to Postgres): {}", e.toString());
            return null;
        }
    }

    private Duration jitterSeconds(long baseSeconds) {
        return Duration.ofMillis(jitterMillis(baseSeconds * 1000));
    }

    private long jitterNanos(long baseMillis) {
        return TimeUnit.MILLISECONDS.toNanos(jitterMillis(baseMillis));
    }

    /** {@code base × (1 ± jitterPct)} — spreads expiries so cache entries don't lapse in synchronized waves. */
    private long jitterMillis(long base) {
        double factor = 1.0 + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * jitterPct;
        return Math.max(1, (long) (base * factor));
    }
}
