package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.identity.KeyKind;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.identity.IdentityAdminService.IssuedKey;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.tenancy.AdminException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import org.springframework.test.context.transaction.TestTransaction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link IdentityAdminService} on a <b>real Postgres</b> (the identity chain uses JSONB/array columns): the
 * org→app→user→key CRUD, D3 chain integrity at write time, and — the point of the whole prerequisite — a
 * freshly issued key resolving through {@link IdentityResolver} to the expected bundle.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@org.springframework.context.annotation.Import({dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class,
        dev.pointsman.gateway.core.store.CoreStore.class})
class IdentityAdminServiceTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type",
                () -> "TIMESTAMP_WITH_TIMEZONE");
        registry.add("spring.flyway.enabled", () -> "true");
    }

    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired UserRepository users;
    @Autowired ApiKeyRepository apiKeys;
    @Autowired dev.pointsman.gateway.tenancy.UsageEventRepository usageEvents;
    @Autowired dev.pointsman.gateway.tenancy.AdminAuditEventRepository auditEvents;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;
    @Autowired dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccounts;
    @Autowired javax.sql.DataSource dataSource;

    private final ApiKeyFactory keyFactory = new ApiKeyFactory("test-pepper", new KeyFormat("test"));
    private IdentityAdminService admin;
    private RecordingInvalidator recording;

    /** Captures which hashes the service invalidates, without Redis (methods overridden, never touch it). */
    private static final class RecordingInvalidator extends IdentityInvalidator {
        final List<String> hashes = new ArrayList<>();

        RecordingInvalidator() {
            super(null);
        }

        @Override
        public void invalidate(String keyHash) {
            hashes.add(keyHash);
        }

        @Override
        public void invalidateAll(List<String> keyHashes) {
            hashes.addAll(keyHashes);
        }
    }

    private dev.pointsman.gateway.registry.ModelRegistry registry;

    @BeforeEach
    void setUp() {
        recording = new RecordingInvalidator();
        registry = org.mockito.Mockito.mock(dev.pointsman.gateway.registry.ModelRegistry.class);
        admin = new IdentityAdminService(orgs, apps, users, apiKeys, keyFactory, usageEvents,
                new dev.pointsman.gateway.tenancy.AdminAuditor(auditEvents), Optional.of(recording),
                freshResolver(),
                registry,
                new EffectiveAllowSetCalculator(true),
                new LimitClamp(orgs, apps, users, new dev.pointsman.gateway.ratelimit.RateLimitProperties(),
                        limitRules),
                new dev.pointsman.gateway.retention.RetentionService(
                        org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class),
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                        new dev.pointsman.gateway.ratelimit.RateLimitProperties(),
                        365, 730, 30, 10_000, false, 365, 90, 90, 3650, 30),
                new dev.pointsman.gateway.core.store.CoreProjector(
                        new org.springframework.jdbc.core.JdbcTemplate(dataSource)),
                new dev.pointsman.gateway.core.store.LimitRuleSnapshot(limitRules),
                null /* PolicyValueSnapshot - reload is null-tolerant in manual slices */,
                limitRules, adminAccounts,
                dev.pointsman.gateway.identity.LimitWriteGuard.enforcerPresent(),
                coreStore /* the key's tree home IS under test here (the key-door slice) */);
    }

    private IdentityResolver freshResolver() {
        // A fresh resolver has a cold L1, so it reads the current DB row rather than a cached bundle.
        return new IdentityResolver(apiKeys, orgs, apps, users, adminAccounts, keyFactory,
                Optional.empty(), new ObjectMapper(), null /* CoreStore - no scopes in this slice */, 50_000L, 10L, 3L, 60L, 5L, 0.2);
    }

    @Test
    void issuesAKeyDownTheChainAndResolvesItToABundle() {
        Organization org = admin.createOrganization("acme", new LimitSpec(1000, 100_000, null, 10, null));
        App app = admin.createApp(org.getId(), "web", LimitSpec.NONE);
        User user = admin.createUser(org.getId(), app.getId(), "u@acme.com",
                new LimitSpec(50, null, null, null, null));

        IssuedKey issued = admin.issueKey(new KeySpec(null, user.getId(), null, null, new LimitSpec(10, null, null, null, null), List.of("gpt-4o-mini"), null, KeyKind.SERVICE, null));

        // D3: the key row carries the validated chain, copied from the user (org + app filled in).
        ApiKey saved = apiKeys.findById(issued.key().getId()).orElseThrow();
        assertThat(saved.getUserId()).isEqualTo(user.getId());
        assertThat(saved.getAppId()).isEqualTo(app.getId());
        assertThat(saved.getOrgId()).isEqualTo(org.getId());

        // The resolver reads the same row → a bundle carrying every level's limits + the allow-list.
        IdentityBundle bundle = freshResolver().resolve(issued.rawKey()).orElseThrow();
        assertThat(bundle.active()).isTrue();
        assertThat(bundle.orgId()).isEqualTo(org.getId());
        assertThat(bundle.userId()).isEqualTo(user.getId());
        // limits live as RULES now - same numbers, read from the only source
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "rpm", issued.key().getId())).orElseThrow().toDomain().budget().intValue()).isEqualTo(10);      // key override
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId("user", "rpm", user.getId())).orElseThrow().toDomain().budget().intValue()).isEqualTo(50);     // user limit
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId("org", "rpm", org.getId())).orElseThrow().toDomain().budget().intValue()).isEqualTo(1000);    // org limit
        // Membership moved to the calculator (Spine ①); the bundle carries the POLICY: a populated
        // list is the key level's EXPLICIT set (D-S2-2 semantics at issue time).
        assertThat(bundle.keyAllow())
                .isEqualTo(new AllowPolicy.Explicit(java.util.Set.of("gpt-4o-mini")));
    }

    @Test
    void rejectsAKeyWhoseOrgContradictsItsUsersOrg() {
        Organization org1 = admin.createOrganization("org1", LimitSpec.NONE);
        Organization org2 = admin.createOrganization("org2", LimitSpec.NONE);
        User user = admin.createUser(org1.getId(), null, "u@org1", LimitSpec.NONE);

        assertThatThrownBy(() -> admin.issueKey(new KeySpec(null, user.getId(), null, org2.getId(), null, null, null, KeyKind.SERVICE, null)))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("Inconsistent identity chain");
    }

    @Test
    void standaloneKeyHasAllNullParentsAndResolves() {
        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, null, new LimitSpec(5, null, null, null, null), null, null, KeyKind.SERVICE, null));

        ApiKey saved = apiKeys.findById(issued.key().getId()).orElseThrow();
        assertThat(saved.getOrgId()).isNull();
        assertThat(saved.getAppId()).isNull();
        assertThat(saved.getUserId()).isNull();

        IdentityBundle bundle = freshResolver().resolve(issued.rawKey()).orElseThrow();
        assertThat(bundle.active()).isTrue();
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "rpm", issued.key().getId())).orElseThrow().toDomain().budget().intValue()).isEqualTo(5);
        assertThat(bundle.keyAllow()).isEqualTo(AllowPolicy.inherit());   // no allow-list → INHERIT (all)
    }

    @Test
    void revokedKeyIsNotUsable() {
        Organization org = admin.createOrganization("acme", LimitSpec.NONE);
        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, org.getId(), null, null, null, KeyKind.SERVICE, null));
        assertThat(freshResolver().resolve(issued.rawKey()).orElseThrow().active()).isTrue();

        admin.revokeKey(issued.key().getId());

        assertThat(apiKeys.findById(issued.key().getId()).orElseThrow().getStatus()).isEqualTo(KeyStatus.REVOKED);
        Optional<IdentityBundle> afterRevoke = freshResolver().resolve(issued.rawKey());
        assertThat(afterRevoke.isEmpty() || !afterRevoke.get().active())
                .as("revoked key must not be usable")
                .isTrue();
    }

    // ── suspend / reactivate + invalidation fan-out ──────────────────────────────

    @Test
    void suspendAndReactivateOrganizationFlipTheResolvedBundle() {
        Organization org = admin.createOrganization("flip-org", LimitSpec.NONE);
        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, org.getId(), null, null, null, KeyKind.SERVICE, null));

        admin.suspendOrganization(org.getId());
        assertThat(freshResolver().resolve(issued.rawKey()).orElseThrow().active())
                .as("suspended org → key inactive").isFalse();

        admin.reactivateOrganization(org.getId());
        assertThat(freshResolver().resolve(issued.rawKey()).orElseThrow().active())
                .as("reactivated org → key active again").isTrue();
    }

    @Test
    void suspendAndReactivateKeyFlipTheResolvedBundle() {
        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, null, null, null, null, KeyKind.SERVICE, null));

        admin.suspendKey(issued.key().getId());
        assertThat(freshResolver().resolve(issued.rawKey()).orElseThrow().active()).isFalse();

        admin.reactivateKey(issued.key().getId());
        assertThat(freshResolver().resolve(issued.rawKey()).orElseThrow().active()).isTrue();
    }

    @Test
    void aRevokedKeyCanNeverBeReactivated() {
        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, null, null, null, null, KeyKind.SERVICE, null));
        admin.revokeKey(issued.key().getId());

        assertThatThrownBy(() -> admin.reactivateKey(issued.key().getId()))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("cannot reactivate a REVOKED key");
    }

    @Test
    void parentMutationFansOutExactlyItsChildKeyHashesAfterCommit() {
        // Chain org → app → user; one key issued via the USER (org_id arrives by D3 copy), one directly
        // under the ORG, and one unrelated standalone key that must NOT be touched.
        Organization org = admin.createOrganization("fanout-org", LimitSpec.NONE);
        App app = admin.createApp(org.getId(), "fanout-app", LimitSpec.NONE);
        User user = admin.createUser(null, app.getId(), "fan@x.com", LimitSpec.NONE);
        IssuedKey viaUser = admin.issueKey(new KeySpec(null, user.getId(), null, null, null, null, null, KeyKind.SERVICE, null));
        IssuedKey viaOrg = admin.issueKey(new KeySpec(null, null, null, org.getId(), null, null, null, KeyKind.SERVICE, null));
        IssuedKey unrelated = admin.issueKey(new KeySpec(null, null, null, null, null, null, null, KeyKind.SERVICE, null));

        admin.suspendOrganization(org.getId());

        // Deferred until commit: firing inside the tx would let a racing resolver re-cache the OLD row.
        assertThat(recording.hashes).as("no invalidation before commit").isEmpty();
        TestTransaction.flagForCommit();
        TestTransaction.end();

        // Exactly the org's two keys — the user-scoped one is enumerable only because D3 denormalized
        // org_id onto its row — and not the unrelated key.
        assertThat(recording.hashes).containsExactlyInAnyOrder(
                viaUser.key().getKeyHash(), viaOrg.key().getKeyHash());
        assertThat(recording.hashes).doesNotContain(unrelated.key().getKeyHash());
    }

    // ── rotation ─────────────────────────────────────────────────────────────────

    @Test
    void rotationCopiesTheChainLimitsModelsAndLabelAndGracesTheOldKey() {
        Organization org = admin.createOrganization("rot-org", LimitSpec.NONE);
        App app = admin.createApp(org.getId(), "rot-app", LimitSpec.NONE);
        User user = admin.createUser(null, app.getId(), "rot@x.com", LimitSpec.NONE);
        IssuedKey old = admin.issueKey(new KeySpec("rot-key", user.getId(), null, null, new LimitSpec(11, 2_000, new java.math.BigDecimal("3.50"), 2, null), List.of("gpt-4o-mini"), null, KeyKind.SERVICE, null));

        IssuedKey fresh = admin.rotateKey(old.key().getId(), java.time.Duration.ofHours(1));

        // The new key is a faithful copy: chain, limit overrides, models, label — but a NEW secret.
        assertThat(fresh.rawKey()).isNotEqualTo(old.rawKey());
        IdentityBundle bundle = freshResolver().resolve(fresh.rawKey()).orElseThrow();
        assertThat(bundle.active()).isTrue();
        assertThat(bundle.orgId()).isEqualTo(org.getId());
        assertThat(bundle.appId()).isEqualTo(app.getId());
        assertThat(bundle.userId()).isEqualTo(user.getId());
        // V36: the OLD key is marked as the rotation's old half, pointing at its successor -
        // and its bundle carries the window end, which the filter turns into the client warning.
        IdentityBundle oldBundle = freshResolver().resolve(old.rawKey()).orElseThrow();
        assertThat(oldBundle.rotationExpiresAt()).isNotNull();
        assertThat(apiKeys.findById(old.key().getId()).orElseThrow().getRotatedTo())
                .isEqualTo(fresh.key().getId());
        // the rotation copied the old key's RULES to the fresh key - the same contract
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "rpm", fresh.key().getId())).orElseThrow().toDomain().budget().intValue()).isEqualTo(11);
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "tpm", fresh.key().getId())).orElseThrow().toDomain().budget().intValue()).isEqualTo(2000);
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "budget", fresh.key().getId())).orElseThrow().toDomain().budget()).isEqualByComparingTo("3.50");
        assertThat(bundle.keyLimits().concurrency()).isEqualTo(2);
        assertThat(bundle.keyAllow())
                .isEqualTo(new AllowPolicy.Explicit(java.util.Set.of("gpt-4o-mini")));
        assertThat(fresh.key().getLabel()).isEqualTo("rot-key");

        // The old key still authenticates during the grace window (expiry set, not yet reached).
        assertThat(freshResolver().resolve(old.rawKey()).orElseThrow().active()).isTrue();
        java.time.Instant expiresAt = apiKeys.findById(old.key().getId()).orElseThrow().getExpiresAt();
        assertThat(expiresAt).isAfter(java.time.Instant.now().plus(java.time.Duration.ofMinutes(55)));
        assertThat(expiresAt).isBefore(java.time.Instant.now().plus(java.time.Duration.ofMinutes(65)));
    }

    /**
     * Review finding 8.8. rotateKey copied every field of the contract except scope_id, so a key
     * authored at a deep group scope re-homed on rotation to its derived mirror, and everything
     * anchored at the authored scope (a policy value, a limit rule) stopped applying to the
     * successor - a widening, live since deep homing shipped, because rotation and deep homing
     * were never exercised together. The javadoc says a rotation is a new secret for the SAME
     * contract; the home is part of the contract.
     */
    @Test
    void rotationKeepsADeepHomedKeyAtItsAuthoredScope() {
        Organization org = admin.createOrganization("rot-deep-org", LimitSpec.NONE);
        var deep = authoredScopeUnder(org.getId(), "rot-deep-team");
        IssuedKey old = admin.issueKey(new KeySpec(null, null, null, org.getId(), null,
                null, null, null, KeyKind.SERVICE, null, deep.id()));
        assertThat(apiKeys.findById(old.key().getId()).orElseThrow().getScopeId()).isEqualTo(deep.id());

        IssuedKey fresh = admin.rotateKey(old.key().getId(), java.time.Duration.ofHours(1));

        assertThat(apiKeys.findById(fresh.key().getId()).orElseThrow().getScopeId())
                .as("the successor keeps the authored home; before the fix it re-homed at the org mirror")
                .isEqualTo(deep.id());
    }

    /** The boundary that must not move: a key with no authored home still rotates onto its
     *  derived chain mirror - copying a null scope leaves the @PrePersist derivation to fill it. */
    @Test
    void rotationOfAMirrorHomedKeyStaysAtTheMirror() {
        Organization org = admin.createOrganization("rot-mirror-org", LimitSpec.NONE);
        IssuedKey old = admin.issueKey(new KeySpec(null, null, null, org.getId(), null,
                null, null, null, KeyKind.SERVICE, null));
        java.util.UUID mirror = apiKeys.findById(old.key().getId()).orElseThrow().getScopeId();
        assertThat(mirror).isEqualTo(dev.pointsman.gateway.core.store.Derivation.credentialScopeId(null, org.getId()));

        IssuedKey fresh = admin.rotateKey(old.key().getId(), java.time.Duration.ofHours(1));

        assertThat(apiKeys.findById(fresh.key().getId()).orElseThrow().getScopeId()).isEqualTo(mirror);
    }

    // ── G09 (September 2026 review) ────────────────────────────────────────────────────
    // ReviewGatewayLaunchTest#expiredKeyRemainsActiveInWarmCache, with the 2.3-second sleep
    // replaced by the injected clock. zeroGraceExpiresTheOldKeyImmediately (below) looked like
    // it covered this and did not: a FRESH resolver has a cold L1 and reads the row, so the
    // cached path was never exercised. This one keeps the SAME resolver warm across the
    // deadline. No Redis in this context, so this is the L1 tier; IdentityResolverTest proves
    // both tiers against a real Redis.

    private IdentityResolver clockedResolver(java.time.Clock clock) {
        return new IdentityResolver(apiKeys, orgs, apps, users, adminAccounts, keyFactory,
                Optional.empty(), new ObjectMapper(), null /* CoreStore - no scopes in this slice */, clock,
                50_000L, 10L, 3L, 60L, 5L, 0.2);
    }

    @Test
    void anExpiredKeyIsRefusedFromAWarmCache() {
        dev.pointsman.gateway.testkit.TestClock clock = new dev.pointsman.gateway.testkit.TestClock(
                java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        // 60s, not the review's 2s: the L1 entry's REAL-time TTL is bounded by this deadline, and
        // a GC pause between the two resolves must not be able to age it out (the clock is what
        // moves here, not the wall)
        IssuedKey expiring = admin.issueKey(new KeySpec("expiring", null, null, null, null, null,
                clock.instant().plusSeconds(60), null, KeyKind.SERVICE, null));
        IdentityResolver warm = clockedResolver(clock);
        assertThat(warm.resolve(expiring.rawKey()).orElseThrow().usableAt(clock.instant())).isTrue();

        clock.advanceSeconds(61);

        IdentityBundle cached = warm.resolve(expiring.rawKey()).orElseThrow();
        assertThat(cached.active()).as("still the warm bundle: this is the path the review measured").isTrue();
        assertThat(cached.usableAt(clock.instant()))
                .as("a key past its expires_at must not authenticate from a warm cache").isFalse();
    }

    @Test
    void aSuspendedParentIsAnEventAndArrivesByInvalidationNotByTheClock() {
        // The sibling the brief asks for, stated for what it is: a parent's status changes only
        // through an admin write, and the write publishes the invalidation that evicts every
        // instance's warm bundle. The clock has nothing to judge here, and nothing changes.
        Organization org = admin.createOrganization("susp-warm-org", LimitSpec.NONE);
        IssuedKey key = admin.issueKey(new KeySpec("under-susp", null, null, org.getId(), null, null,
                null, null, KeyKind.SERVICE, null));
        IdentityResolver warm = clockedResolver(java.time.Clock.systemUTC());
        assertThat(warm.resolve(key.rawKey()).orElseThrow().usableAt(java.time.Instant.now())).isTrue();
        recording.hashes.clear();

        admin.suspendOrganization(org.getId());
        TestTransaction.flagForCommit();
        TestTransaction.end();
        TestTransaction.start();

        assertThat(recording.hashes).as("the write published the key's invalidation").contains(key.key().getKeyHash());
        warm.evictLocal(key.key().getKeyHash());                         // what the listener does on receipt
        assertThat(warm.resolve(key.rawKey()).orElseThrow().usableAt(java.time.Instant.now()))
                .as("re-read after eviction: the suspended parent fails closed").isFalse();
    }

    @Test
    void zeroGraceExpiresTheOldKeyImmediately() {
        IssuedKey old = admin.issueKey(new KeySpec("zero-grace", null, null, null, null, null, null, KeyKind.SERVICE, null));
        assertThat(freshResolver().resolve(old.rawKey()).orElseThrow().active()).isTrue();

        admin.rotateKey(old.key().getId(), java.time.Duration.ZERO);

        // grace = 0 → expires_at = now → inactive on the very next resolve (no sleeping needed).
        assertThat(freshResolver().resolve(old.rawKey()).orElseThrow().active()).isFalse();
    }

    @Test
    void onlyActiveKeysRotate() {
        IssuedKey revoked = admin.issueKey(new KeySpec("r1", null, null, null, null, null, null, KeyKind.SERVICE, null));
        admin.revokeKey(revoked.key().getId());
        assertThatThrownBy(() -> admin.rotateKey(revoked.key().getId(), java.time.Duration.ofHours(1)))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("cannot rotate a REVOKED key");

        IssuedKey suspended = admin.issueKey(new KeySpec("r2", null, null, null, null, null, null, KeyKind.SERVICE, null));
        admin.suspendKey(suspended.key().getId());
        assertThatThrownBy(() -> admin.rotateKey(suspended.key().getId(), java.time.Duration.ofHours(1)))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("cannot rotate a SUSPENDED key");
    }

    @Test
    void rotationWritesTwoLinkedAuditRows() {
        IssuedKey old = admin.issueKey(new KeySpec("audit-rot", null, null, null, null, null, null, KeyKind.SERVICE, null));
        IssuedKey fresh = admin.rotateKey(old.key().getId(), java.time.Duration.ofHours(2));

        TestTransaction.flagForCommit();
        TestTransaction.end();

        String oldId = old.key().getId().toString();
        String newId = fresh.key().getId().toString();
        var rows = auditEvents.findAll();
        var issueRow = rows.stream().filter(e -> e.getAction().equals("key.issue")
                && newId.equals(e.getTargetId())).findFirst().orElseThrow();
        assertThat(issueRow.getDetail()).containsEntry("rotated_from", oldId);   // linked →
        var rotateRow = rows.stream().filter(e -> e.getAction().equals("key.rotate")
                && oldId.equals(e.getTargetId())).findFirst().orElseThrow();
        assertThat(rotateRow.getDetail()).containsEntry("rotated_to", newId);    // ← linked
        assertThat(rotateRow.getDetail()).containsKey("grace_expires_at");
    }

    // ── audit trail ──────────────────────────────────────────────────────────────

    @Test
    void everyMutationTypeWritesTheExpectedAuditRow() {
        Organization org = admin.createOrganization("audit-org", LimitSpec.NONE);
        App app = admin.createApp(org.getId(), "audit-app", LimitSpec.NONE);
        User user = admin.createUser(null, app.getId(), "audit@x.com", LimitSpec.NONE);
        IssuedKey key = admin.issueKey(new KeySpec("audit-key", user.getId(), null, null, null, null, null, KeyKind.SERVICE, null));
        admin.suspendOrganization(org.getId());
        admin.reactivateOrganization(org.getId());
        admin.updateKeyLimits(key.key().getId(), new LimitSpec(9, null, null, null, null));
        admin.revokeKey(key.key().getId());

        TestTransaction.flagForCommit();
        TestTransaction.end();

        // Other committed tests share this container — scope every assertion to THIS test's ids.
        String keyId = key.key().getId().toString();
        String orgId = org.getId().toString();
        var rows = auditEvents.findAll();
        assertThat(rows.stream().filter(e -> keyId.equals(e.getTargetId()))
                .map(dev.pointsman.gateway.tenancy.AdminAuditEvent::getAction))
                .contains("key.issue", "key.update_limits", "key.revoke");
        assertThat(rows.stream().filter(e -> orgId.equals(e.getTargetId()))
                .map(dev.pointsman.gateway.tenancy.AdminAuditEvent::getAction))
                .contains("org.create", "org.suspend", "org.reactivate");
        assertThat(rows.stream().map(dev.pointsman.gateway.tenancy.AdminAuditEvent::getAction))
                .contains("app.create", "user.create");

        var issueRow = rows.stream()
                .filter(e -> e.getAction().equals("key.issue") && keyId.equals(e.getTargetId()))
                .findFirst().orElseThrow();
        assertThat(issueRow.getTargetType()).isEqualTo("API_KEY");
        assertThat(issueRow.getActor()).isEqualTo("system");   // no SecurityContext in this test
        assertThat(issueRow.getDetail()).containsEntry("label", "audit-key");
        // One real transition = one row (a same-state call early-returns before the audit).
        long suspendRows = rows.stream()
                .filter(e -> e.getAction().equals("org.suspend") && orgId.equals(e.getTargetId())).count();
        assertThat(suspendRows).isEqualTo(1);
    }

    @Test
    void aRolledBackMutationLeavesNoAuditRow() {
        // The audit write joins the mutation's transaction (deliberately the OPPOSITE of the
        // invalidator's after-commit timing): commit ⇒ both, rollback ⇒ neither.
        Organization org = admin.createOrganization("rollback-org", LimitSpec.NONE);
        admin.suspendOrganization(org.getId());
        String orgId = org.getId().toString();

        // In-transaction the rows are visible…
        assertThat(auditEvents.findAll())
                .filteredOn(e -> orgId.equals(e.getTargetId()))
                .extracting(dev.pointsman.gateway.tenancy.AdminAuditEvent::getAction)
                .contains("org.create", "org.suspend");

        // …then the transaction ROLLS BACK (TestTransaction.end() without flagForCommit).
        TestTransaction.end();
        TestTransaction.start();

        assertThat(auditEvents.findAll())
                .filteredOn(e -> orgId.equals(e.getTargetId()))
                .as("a rolled-back mutation must leave no audit evidence")
                .isEmpty();
    }

    @Test
    void keyMutationInvalidatesOnlyItsOwnHashAfterCommit() {
        Organization org = admin.createOrganization("one-key-org", LimitSpec.NONE);
        IssuedKey target = admin.issueKey(new KeySpec(null, null, null, org.getId(), null, null, null, KeyKind.SERVICE, null));
        IssuedKey sibling = admin.issueKey(new KeySpec(null, null, null, org.getId(), null, null, null, KeyKind.SERVICE, null));

        admin.updateKeyLimits(target.key().getId(), new LimitSpec(99, null, null, null, null));

        TestTransaction.flagForCommit();
        TestTransaction.end();

        // A key-level change is not a fan-out: its own hash only, never the sibling under the same org.
        assertThat(recording.hashes).containsExactly(target.key().getKeyHash());
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "rpm", target.key().getId())).orElseThrow().toDomain().budget().intValue()).isEqualTo(99);
    }

    // ── Spine ① allow-policy writes (REQ-S2-04 / REQ-S2-09 / REQ-S2-10) ────────

    @Test
    void anExplicitEmptyAllowListIsRefusedAtEveryLevel() {
        // REQ-S2-04: no code path may read ∅ as ∞ — the ambiguous write is impossible to author.
        Organization org = admin.createOrganization("empty-allow-org", LimitSpec.NONE);
        for (List<String> empty : java.util.Arrays.<List<String>>asList(List.of(), null)) {
            assertThatThrownBy(() -> admin.updateAllowPolicy(IdentityAdminService.Level.ORG,
                    org.getId(), AllowPolicyKind.EXPLICIT, empty))
                    .isInstanceOf(AdminException.class)
                    .hasMessageContaining("allowlist_empty_invalid");
        }
        // INHERIT is the way to say "no restriction here" — and it clears the stored set.
        admin.updateAllowPolicy(IdentityAdminService.Level.ORG, org.getId(),
                AllowPolicyKind.INHERIT, null);
        Organization reread = orgs.findById(org.getId()).orElseThrow();
        assertThat(reread.getAllowPolicy()).isEqualTo(AllowPolicyKind.INHERIT);
        assertThat(reread.getAllowedModels()).isNull();
    }

    @Test
    void aMisspelledKeyPolicyVocabularyIsRefusedByTheDoorNotTheDatabase() {
        // Two of the four key-policy fields went through the closed-vocabulary helper and two did
        // not; the two that did not reached the V11 CHECK on Postgres and came back as an
        // integrity error wearing a 500. The door is the wall: a clean 400 naming the field.
        Organization org = admin.createOrganization("vocab-door-org", LimitSpec.NONE);
        User user = admin.createUser(org.getId(), null, "vocab-door@t.io", LimitSpec.NONE);
        IssuedKey key = admin.issueKey(new KeySpec(null, user.getId(), null, null, null, null, null, KeyKind.SERVICE, null));
        UUID keyId = key.key().getId();

        assertThatThrownBy(() -> admin.updateKeyPolicy(keyId, null, "resolve-onyl", null, null, null, null))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("unknown_model");
        assertThatThrownBy(() -> admin.updateKeyPolicy(keyId, null, null, "substitue", null, null, null))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("on_denied");
        // the legal values still land, case-folded like their siblings
        admin.updateKeyPolicy(keyId, null, "Resolve-Only", "SUBSTITUTE", null, null, null);
        ApiKey reread = apiKeys.findById(keyId).orElseThrow();
        assertThat(reread.getResolutionUnknownModel()).isEqualTo("resolve-only");
        assertThat(reread.getResolutionOnDenied()).isEqualTo("substitute");
    }

    @Test
    void theKeysOmittedModelOverrideIsAClosedVocabularyAndTheTenantDefaultInvalidatesEveryKeyOfTheTenant() {
        Organization org = admin.createOrganization("v65-org", LimitSpec.NONE);
        User user = admin.createUser(org.getId(), null, "v65@t.io", LimitSpec.NONE);
        IssuedKey key = admin.issueKey(new KeySpec(null, user.getId(), null, null, null, null, null, KeyKind.SERVICE, null));
        UUID keyId = key.key().getId();

        assertThatThrownBy(() -> admin.updateKeyPolicy(keyId, null, null, null, null, null, null, "fail"))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("omitted_model");
        admin.updateKeyPolicy(keyId, null, null, null, null, null, null, "Refuse");
        assertThat(apiKeys.findById(keyId).orElseThrow().getResolutionOmittedModel()).isEqualTo("refuse");
        admin.updateKeyPolicy(keyId, null, null, null, null, null, null, null);     // null clears: the global setting
        assertThat(apiKeys.findById(keyId).orElseThrow().getResolutionOmittedModel()).isNull();

        recording.hashes.clear();
        admin.updateOrganizationDefaultModel(org.getId(), "  tenant-default ");
        assertThat(orgs.findById(org.getId()).orElseThrow().getDefaultModel()).isEqualTo("tenant-default");
        TestTransaction.flagForCommit();
        TestTransaction.end();                                      // the fan-out is after commit
        assertThat(recording.hashes).contains(key.key().getKeyHash());
        assertThatThrownBy(() -> admin.updateOrganizationDefaultModel(org.getId(), "m".repeat(201)))
                .isInstanceOf(AdminException.class).hasMessageContaining("200");
        admin.updateOrganizationDefaultModel(org.getId(), " ");
        assertThat(orgs.findById(org.getId()).orElseThrow().getDefaultModel()).isNull();
    }

    @Test
    void theTenantDefaultReachCountsActiveKeysOnlyOnPostgres() {
        Organization org = admin.createOrganization("v65-reach", LimitSpec.NONE);
        User user = admin.createUser(org.getId(), null, "v65-reach@t.io", LimitSpec.NONE);
        UUID a = admin.issueKey(new KeySpec(null, user.getId(), null, null, null, null, null, KeyKind.SERVICE, null)).key().getId();
        UUID b = admin.issueKey(new KeySpec(null, user.getId(), null, null, null, null, null, KeyKind.SERVICE, null)).key().getId();
        UUID c = admin.issueKey(new KeySpec(null, user.getId(), null, null, null, null, null, KeyKind.SERVICE, null)).key().getId();
        admin.updateKeyPolicy(a, "own-model", null, null, null, null, null, "refuse");
        admin.updateKeyPolicy(b, null, null, null, null, null, null, "refuse");
        admin.revokeKey(c);                                         // revoked keys are not reached
        assertThat(admin.defaultModelReach(org.getId()))
                .isEqualTo(new IdentityAdminService.DefaultModelReach(2, 1, 1, 2));
    }

    @Test
    void aGrantShadowedByTheLevelAboveWarnsButWrites() {
        // REQ-S2-09: hygiene, not rejection — the write lands, the warning names the shadowing
        // level, and the fan-out invalidation covers the user's keys (REQ-S2-10).
        Organization org = admin.createOrganization("shadow-org", LimitSpec.NONE);
        admin.updateAllowPolicy(IdentityAdminService.Level.ORG, org.getId(),
                AllowPolicyKind.EXPLICIT, List.of("m-allowed"));
        User user = admin.createUser(org.getId(), null, "shadowed@t.io", LimitSpec.NONE);
        IssuedKey key = admin.issueKey(new KeySpec(null, user.getId(), null, null, null, null, null, KeyKind.SERVICE, null));
        recording.hashes.clear();

        var write = admin.updateAllowPolicy(IdentityAdminService.Level.USER, user.getId(),
                AllowPolicyKind.EXPLICIT, List.of("m-allowed", "m-shadowed"));

        assertThat(write.warnings()).anySatisfy(w -> assertThat(w)
                .contains("shadowed_grant_warning")
                .contains("m-shadowed")
                .contains("org"));
        assertThat(users.findById(user.getId()).orElseThrow().getAllowedModels())
                .containsExactly("m-allowed", "m-shadowed");   // stored verbatim (rows never edited)

        TestTransaction.flagForCommit();
        TestTransaction.end();
        assertThat(recording.hashes).contains(key.key().getKeyHash());
    }

    // ── Arc D census, finding 1: the warnings speak the calculator's law ────────
    // Red-first evidence, with the census corrected BY the red run: the retired-grant
    // test FAILED against the hand-rolled chain walk (chainAbove + per-level contains)
    // - the one behavioural divergence, the lifecycle filter. The successor test
    // PASSED against the old walk, falsifying the census's successor-divergence claim:
    // expansion runs AFTER intersection, so any above-level exclusion kills a model
    // before expansion could save it - the verdicts cannot differ on that step. It
    // stays as the pin that the fold PRESERVES that agreement (and now for the right
    // reason: the calculator's own stand-in logic, not a coincidental contains()).

    private static dev.pointsman.gateway.registry.RegistrySnapshot registrySnapshot(
            java.util.Map<String, dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry> models) {
        return new dev.pointsman.gateway.registry.RegistrySnapshot(
                1, models, java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
    }

    private static dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry modelEntry(
            String id, dev.pointsman.gateway.registry.Lifecycle lifecycle, String successor) {
        return new dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry("openai", id,
                null, null, null, null, java.util.Map.of(), null, null, List.of(),
                lifecycle, null, successor, null, null);
    }

    @Test
    void aGrantWhoseSuccessorStandsInIsNotWarnedAsShadowed() {
        // m-old is RETIRED with live successor m-new, and the org level allows BOTH names.
        // The runtime serves the grant through successorExpand, so it is effective and no
        // warning may fire - including no retired-inert warning, which the naive reading of
        // the new lifecycle check would emit if it ran before the stand-in test.
        org.mockito.Mockito.when(registry.snapshot()).thenReturn(registrySnapshot(java.util.Map.of(
                "m-old", modelEntry("m-old", dev.pointsman.gateway.registry.Lifecycle.RETIRED, "m-new"),
                "m-new", modelEntry("m-new", dev.pointsman.gateway.registry.Lifecycle.ACTIVE, null))));
        Organization org = admin.createOrganization("successor-org", LimitSpec.NONE);
        admin.updateAllowPolicy(IdentityAdminService.Level.ORG, org.getId(),
                AllowPolicyKind.EXPLICIT, List.of("m-old", "m-new"));
        User user = admin.createUser(org.getId(), null, "successor@t.io", LimitSpec.NONE);

        var write = admin.updateAllowPolicy(IdentityAdminService.Level.USER, user.getId(),
                AllowPolicyKind.EXPLICIT, List.of("m-old", "m-new"));

        assertThat(write.warnings())
                .as("a grant the runtime honours through its successor must not be warned about")
                .isEmpty();
    }

    @Test
    void aRetiredGrantWithNoStandInIsWarnedAsInert() {
        // m-gone is RETIRED with no successor. It passes the dangling check (it IS in the
        // snapshot) and no level shadows it, yet the runtime lifecycle filter drops it - the
        // hand-rolled walk said nothing, which is a granted control that silently does nothing.
        org.mockito.Mockito.when(registry.snapshot()).thenReturn(registrySnapshot(java.util.Map.of(
                "m-gone", modelEntry("m-gone", dev.pointsman.gateway.registry.Lifecycle.RETIRED, null),
                "m-live", modelEntry("m-live", dev.pointsman.gateway.registry.Lifecycle.ACTIVE, null))));
        Organization org = admin.createOrganization("retired-org", LimitSpec.NONE);

        var write = admin.updateAllowPolicy(IdentityAdminService.Level.ORG, org.getId(),
                AllowPolicyKind.EXPLICIT, List.of("m-gone", "m-live"));

        assertThat(write.warnings())
                .as("a RETIRED grant with no stand-in is inert at runtime and must say so")
                .anySatisfy(w -> assertThat(w).contains("retired").contains("m-gone"));
    }

    // ── Arc D step 2: allow-list writes dual-write their policy_value row ───────

    @Autowired dev.pointsman.gateway.core.store.PolicyValueRepository policyValues;

    /** The dual-write listener is inert in this slice (no CoreProjector bean), so the scope
     *  rows the production listener writes at org creation are seeded here - policy_value's
     *  FK needs them, and the projector's scope-exists guard correctly skips without them. */
    private void seedOrgScope(UUID orgId) {
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        UUID root = dev.pointsman.gateway.core.store.Derivation.rootScopeId();
        UUID orgScope = dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId);
        // entity-built schema (create-drop, no Flyway): no column defaults, so status and
        // created_at are supplied explicitly
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, "
                + "created_at) values (?, null, 'PLATFORM', 'Platform', 'platform', ?, 0, "
                + "'ACTIVE', now()) on conflict (id) do nothing", root, root.toString());
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, "
                + "created_at) values (?, ?, 'TENANT', 'Org', ?, ?, 1, 'ACTIVE', now()) "
                + "on conflict (id) do nothing",
                orgScope, root, "org-" + orgId.toString().substring(0, 8),
                root + "/" + orgScope);
    }

    @Test
    void anAllowPolicyWriteLandsInBothRepresentations() {
        // M-ALLOW-DUALWRITE-DROPPED's pin. The row id is V39's deterministic id, so the
        // migration and this hook write THE SAME ROW - coverage is a property, not timing.
        Organization org = admin.createOrganization("dual-write-org", LimitSpec.NONE);
        seedOrgScope(org.getId());
        UUID scopeRowId = dev.pointsman.gateway.core.store.Derivation.allowPolicyScopeRowId(
                dev.pointsman.gateway.core.store.Derivation.orgScopeId(org.getId()));

        // Assertions read the DATABASE via JDBC, not the repository: the projector writes
        // with raw JDBC, and JPA's first-level cache would happily show a stale entity for
        // the rewrite below - the known JPA-buffer gotcha, dodged rather than fought.
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        admin.updateAllowPolicy(IdentityAdminService.Level.ORG, org.getId(),
                AllowPolicyKind.EXPLICIT, List.of("m-b", "m-a"));
        assertThat(jdbc.queryForObject(
                "select subject_kind from policy_value where id = ?", String.class, scopeRowId))
                .isEqualTo("SCOPE");
        assertThat(jdbc.queryForObject(
                "select \"value\" from policy_value where id = ?", String.class, scopeRowId))
                .isEqualTo("[\"m-a\",\"m-b\"]");

        // A rewrite replaces in place; INHERIT is absence, not an empty row.
        admin.updateAllowPolicy(IdentityAdminService.Level.ORG, org.getId(),
                AllowPolicyKind.EXPLICIT, List.of("m-a"));
        assertThat(jdbc.queryForObject(
                "select \"value\" from policy_value where id = ?", String.class, scopeRowId))
                .isEqualTo("[\"m-a\"]");
        admin.updateAllowPolicy(IdentityAdminService.Level.ORG, org.getId(),
                AllowPolicyKind.INHERIT, null);
        assertThat(jdbc.queryForObject(
                "select count(*) from policy_value where id = ?", Integer.class, scopeRowId))
                .as("INHERIT is no opinion - the projected row is deleted, never emptied")
                .isZero();
    }

    @Test
    void anIssuedKeysAllowListProjectsAsItsCredentialRow() {
        Organization org = admin.createOrganization("key-allow-org", LimitSpec.NONE);
        seedOrgScope(org.getId());
        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, org.getId(), null,
                List.of("m-b", "m-a"), null, KeyKind.SERVICE, null));
        var row = policyValues.findById(
                dev.pointsman.gateway.core.store.Derivation.allowPolicyCredentialRowId(
                        issued.key().getId())).orElseThrow().toDomain();
        assertThat(row.subjectKind())
                .isEqualTo(dev.pointsman.gateway.core.policy.PolicySubject.CREDENTIAL);
        assertThat(row.subjectId()).isEqualTo(issued.key().getId());
        assertThat(row.scopeId()).isEqualTo(
                dev.pointsman.gateway.core.store.Derivation.orgScopeId(org.getId()));
        assertThat(row.value()).containsExactlyInAnyOrder("m-a", "m-b");

        // The user level does NOT dual-write - the honest interim, pinned at the hook too.
        User user = admin.createUser(org.getId(), null, "interim@t.io", LimitSpec.NONE);
        admin.updateAllowPolicy(IdentityAdminService.Level.USER, user.getId(),
                AllowPolicyKind.EXPLICIT, List.of("m-a"));
        assertThat(policyValues.findAll().stream()
                .map(dev.pointsman.gateway.core.store.PolicyValueEntity::toDomain)
                .filter(p -> p.subjectKind() == dev.pointsman.gateway.core.policy.PolicySubject.PRINCIPAL))
                .as("no PRINCIPAL rows until users are principals").isEmpty();
    }

    // ── Arc D2: the resolved path rides the bundle ──────────────────────────────

    @Autowired dev.pointsman.gateway.core.store.CoreStore coreStore;

    /** freshResolver passes a null CoreStore (most tests predate scopes); this one carries the
     *  real store, because the pin IS that the path is resolved at bundle build. */
    private IdentityResolver resolverWithStore() {
        return new IdentityResolver(apiKeys, orgs, apps, users, adminAccounts, keyFactory,
                Optional.empty(), new ObjectMapper(), coreStore,
                50_000L, 10L, 3L, 60L, 5L, 0.2);
    }

    @Test
    void theResolvedPathRidesTheBundle() {
        // M-PATH-NOT-ON-BUNDLE's pin: the path is resolved ONCE, at bundle build - a resolver
        // that skips it makes the flip silently pay the fallback on every request, which is
        // the exact cost this slice exists to remove.
        Organization org = admin.createOrganization("path-rides-org", LimitSpec.NONE);
        seedOrgScope(org.getId());
        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, org.getId(), null,
                null, null, KeyKind.SERVICE, null));

        IdentityBundle bundle = resolverWithStore().resolve(issued.rawKey()).orElseThrow();

        UUID orgScope = dev.pointsman.gateway.core.store.Derivation.orgScopeId(org.getId());
        assertThat(bundle.scopeId()).isEqualTo(orgScope);
        assertThat(bundle.resolvedPath())
                .as("the path rides the bundle - zero queries at request time")
                .isNotNull();
        assertThat(bundle.resolvedPath().fromTargetToRoot().get(0).id()).isEqualTo(orgScope);
        assertThat(bundle.resolvedPath().fromTargetToRoot().get(
                bundle.resolvedPath().fromTargetToRoot().size() - 1).kind())
                .isEqualTo(dev.pointsman.gateway.core.scope.ScopeRef.Kind.PLATFORM);
    }

    @Test
    void anUnprojectedScopeRidesAsNullNeverAnError() {
        // The degradation contract: no scope row (nothing seeded here) means a null path and a
        // working bundle - the request path falls back to the derivation, counted there.
        Organization org = admin.createOrganization("unprojected-org", LimitSpec.NONE);
        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, org.getId(), null,
                null, null, KeyKind.SERVICE, null));
        IdentityBundle bundle = resolverWithStore().resolve(issued.rawKey()).orElseThrow();
        assertThat(bundle.active()).isTrue();
        assertThat(bundle.resolvedPath()).isNull();
    }

    // -- the key's home in the scope tree (the key door learns the tree) --------------------

    private dev.pointsman.gateway.core.scope.ScopeRef authoredScopeUnder(UUID orgId, String slug) {
        // This slice has no entity-listener dual-write, so mirror the org into the tree the way
        // the projector would have - same derived ids, so the world is indistinguishable.
        var projector = new dev.pointsman.gateway.core.store.CoreProjector(
                new org.springframework.jdbc.core.JdbcTemplate(dataSource));
        java.time.Instant now = java.time.Instant.now();
        projector.ensureRoot(now);
        projector.projectOrganization(orgId, "org-" + slug, "ACTIVE", now);
        return coreStore.createScope(
                dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId),
                dev.pointsman.gateway.core.scope.ScopeRef.Kind.GROUP,
                slug, slug, null, now);
    }

    @Test
    void scopeHomedKeyStoresItsDeclaredHome() {
        Organization org = admin.createOrganization("tree-org", LimitSpec.NONE);
        var deep = authoredScopeUnder(org.getId(), "ml-team");

        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, org.getId(), null,
                null, null, null, KeyKind.SERVICE, null, deep.id()));

        assertThat(apiKeys.findById(issued.key().getId()).orElseThrow().getScopeId())
                .isEqualTo(deep.id());
    }

    /**
     * M-A-KEYS-OWN-LIMIT-FOLLOWS-THE-KEY. A key's own limits are facts about the key, not about
     * a place. They attached at the key's STORED HOME, and under the shipped default the walked
     * path derives from the chain and never visits an authored home - so a deep-homed key's own
     * rate limit enforced NOWHERE while both read surfaces said it applied (four readings on
     * file). The rule attaches at the DERIVED chain mirror instead, which is an ancestor of any
     * home the key door admits and therefore on both paths by construction. RED before the fix:
     * the rule sat at the deep scope.
     */
    @Test
    void aDeepHomedKeysOwnLimitAttachesAtItsChainMirror() {
        Organization org = admin.createOrganization("own-limit-org", LimitSpec.NONE);
        var deep = authoredScopeUnder(org.getId(), "deep-team");

        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, org.getId(),
                new LimitSpec(2, null, null, null, null), List.of("m-a"), null, null,
                KeyKind.SERVICE, null, deep.id()));

        UUID mirror = dev.pointsman.gateway.core.store.Derivation.credentialScopeId(null, org.getId());
        assertThat(apiKeys.findById(issued.key().getId()).orElseThrow().getScopeId())
                .as("the key still HOMES at the deep scope - what it inherits is unchanged")
                .isEqualTo(deep.id());
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation
                        .limitRuleId("key", "rpm", issued.key().getId())).orElseThrow().toDomain().scopeId())
                .as("its OWN limit sits at the chain mirror, on the derived path and the stored path both")
                .isEqualTo(mirror);
        assertThat(policyValues.findById(dev.pointsman.gateway.core.store.Derivation
                        .allowPolicyCredentialRowId(issued.key().getId())).orElseThrow().toDomain().scopeId())
                .as("its OWN allow-list row follows it for the same reason")
                .isEqualTo(mirror);
    }

    /**
     * M-AN-APP-KEY-HOMES-INSIDE-ITS-APP. The reason the mirror is an ancestor of every admitted
     * home has to be true of what the door admits, not of what happens to be in the tree today.
     * The org door already requires the home inside the org's subtree; an app-door key whose
     * home lies under a DIFFERENT group would have an app mirror off its stored path - and would
     * also be a key whose chain position and tree home contradict each other. Refused by name.
     */
    @Test
    void anAppDoorKeyCannotHomeOutsideItsAppsGroup() {
        Organization org = admin.createOrganization("app-home-org", LimitSpec.NONE);
        App app = admin.createApp(org.getId(), "web", LimitSpec.NONE);
        var elsewhere = authoredScopeUnder(org.getId(), "other-team");

        assertThatThrownBy(() -> admin.issueKey(new KeySpec(null, null, app.getId(), org.getId(),
                null, null, null, null, KeyKind.SERVICE, null, elsewhere.id())))
                .isInstanceOf(dev.pointsman.gateway.tenancy.AdminException.class)
                .hasMessageContaining("homes inside");
    }

    @Test
    void absentScopeKeepsTheDerivedChainMirror() {
        Organization org = admin.createOrganization("mirror-org", LimitSpec.NONE);

        IssuedKey issued = admin.issueKey(new KeySpec(null, null, null, org.getId(), null,
                null, null, KeyKind.SERVICE, null));

        assertThat(apiKeys.findById(issued.key().getId()).orElseThrow().getScopeId())
                .isEqualTo(dev.pointsman.gateway.core.store.Derivation.orgScopeId(org.getId()));
    }

    @Test
    void unknownScopeIsRefused() {
        Organization org = admin.createOrganization("unknown-scope-org", LimitSpec.NONE);
        UUID nowhere = UUID.randomUUID();

        assertThatThrownBy(() -> admin.issueKey(new KeySpec(null, null, null, org.getId(), null,
                null, null, null, KeyKind.SERVICE, null, nowhere)))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("unknown scope");
    }

    @Test
    void platformRootIsNotALegalHomeForAKey() {
        Organization org = admin.createOrganization("root-refusal-org", LimitSpec.NONE);
        // The root always exists in a real world (V25 / boot self-seed); mirror that here so
        // the refusal under test is the KIND refusal, not an absent-row 404.
        new dev.pointsman.gateway.core.store.CoreProjector(
                new org.springframework.jdbc.core.JdbcTemplate(dataSource))
                .ensureRoot(java.time.Instant.now());

        assertThatThrownBy(() -> admin.issueKey(new KeySpec(null, null, null, org.getId(), null,
                null, null, null, KeyKind.SERVICE, null,
                dev.pointsman.gateway.core.store.Derivation.rootScopeId())))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("platform root");
    }

    /** The no-leak pin: a scope in ANOTHER tenant's subtree answers exactly like one that does
     *  not exist, so the key door confirms nothing about other tenants' trees. */
    @Test
    void anotherTenantsScopeReadsAsUnknown() {
        Organization mine = admin.createOrganization("mine-org", LimitSpec.NONE);
        Organization theirs = admin.createOrganization("theirs-org", LimitSpec.NONE);
        var theirDeep = authoredScopeUnder(theirs.getId(), "their-team");

        assertThatThrownBy(() -> admin.issueKey(new KeySpec(null, null, null, mine.getId(), null,
                null, null, null, KeyKind.SERVICE, null, theirDeep.id())))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("unknown scope");
    }

    @Test
    void standaloneKeyCannotDeclareAScopeHome() {
        Organization org = admin.createOrganization("anchor-org", LimitSpec.NONE);
        var deep = authoredScopeUnder(org.getId(), "somewhere");

        assertThatThrownBy(() -> admin.issueKey(new KeySpec(null, null, null, null, null,
                null, null, null, KeyKind.SERVICE, null, deep.id())))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("organization");
    }
}
