package dev.pointsman.gateway;

import dev.pointsman.gateway.identity.KeyKind;

import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.identity.Organization;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The cutover boot proof: on a fresh Postgres, <b>Flyway applies V1+V2 and Hibernate's
 * {@code ddl-auto: validate} accepts the schema</b> — the production boot posture, end to end. If any
 * entity mapping and the hand-written migrations disagree (a column type, a missing column), this
 * context refuses to start and the suite goes red.
 *
 * <p>Beyond booting, it proves the Flyway-created schema actually <em>serves</em> the identity path:
 * an org + a key with the exotic column types ({@code TEXT[]} {@code allowed_models},
 * {@code NUMERIC(18,6)} budget, {@code TIMESTAMPTZ}) round-trip through
 * {@link IdentityAdminService} → {@link IdentityResolver} on the migrated tables.
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class FlywayValidateBootTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void productionBootPosture(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        r.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        // The production posture the main application.yml ships — overriding the H2 test profile.
        r.add("spring.flyway.enabled", () -> "true");
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;

    @Autowired
    dev.pointsman.gateway.identity.OrganizationRepository orgs;

    @Autowired
    dev.pointsman.gateway.identity.AppRepository apps;

    @Autowired
    dev.pointsman.gateway.identity.UserRepository users;

    @Autowired
    IdentityAdminService admin;

    @Autowired
    IdentityResolver resolver;

    @Autowired
    dev.pointsman.gateway.registry.admin.RegistryModelRepository registryModels;

    @Autowired
    dev.pointsman.gateway.registry.admin.RegistryVersionRepository registryVersions;

    @Autowired
    dev.pointsman.gateway.registry.admin.RegistryProviderRepository registryProviders;
    @Autowired
    dev.pointsman.gateway.registry.admin.RegistryProviderAdminService providerAdmin;

    @Test
    void flywayMigratesAndValidateAcceptsAndTheSchemaServesTheIdentityPath() {
        // Flyway applied both baselines (the context booting at all means validate accepted them).
        List<String> applied = jdbc.queryForList(
                "select version from flyway_schema_history where success order by installed_rank",
                String.class);
        assertThat(applied).containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12",
                "13",    // V13 workspace_memberships (P1a)
                "14",    // V14 usage_events failures + latency (ledger Phase A)
                "15",    // V15 guardrail_settings (P5b — guardrails DB-truth)
                "16",    // V16 guardrail_settings.tenant_policy (P5c — operator's per-rule lever)
                "17",    // V17 guardrail_tenant_settings (P5c — per-org restrict-only overrides)
                "18",    // V18 hierarchy list composite indexes (Slice 1a — scale-ready drill)
                "19",    // V19 user-tier list composite indexes (Slice 1b — Users tier)
                "20",    // V20 budget_rollup (Slice 3a — the spend rollup)
                "21",    // V21 config cleanup (model_limits dropped; budget_window documented reserved)
                "22",    // V22 decision_log (tenant, ts DESC) — the P6a feed's tenant-scoped index
                "23",    // V23 organizations.retention_days (retention-a — the per-tenant retention knob)
                "24",    // V24 platform tenancy core: scopes/principals/grants (CORE-1b — nothing reads them yet)
                "25",    // V25 identity projection into the core (CORE-2a — the mapping hypotheses, shadow-tested in 2b)
                "26",    // V26 credential scope: api_keys.scope_id, derived + backfilled (nothing reads it yet)
                "27",    // V27 guardrail tenant settings scope: makes a group-scoped row expressible
                "28",    // V28 scope IS the row's identity: (scope_id, rule_key) PK, NOT NULL - group rows land
                "29",    // V29 allowed-models rule retired: identity allow-set is the ONE model-access mechanism
                "30",    // V30 limit_rules: the limit rule takes shape - stored, read by nothing yet
                "31",
                "32",   // V32 the limit columns go (rules are the one representation)
                "33",   // V33 degrade names its target (degrade_to on limit_rules)
                "34",   // V34 a credential says whose it is (kind + owner_account_id on api_keys)
                "35",   // V35 the key format breaks clean (pre-V35 keys are VOID, rows deleted)
                "36",   // V36 a forgotten deployment says so (rotated_to + pepper_fingerprint)
                "37",   // V37 prompt-cache pricing (models cache rate pair + usage_events pricing_model_version)
                "38",   // V38 policy_value (Arc B: tree-scoped policy storage, INTERSECT only, nothing reads it)
                "39",   // V39 allow-lists project into policy_value (Arc D step 1; user level deliberately absent)
                "40",   // V40 decision_log.served_arm (the reward's arm gets its own column; action stays the pick)
                "41",   // V41 drops models.routing_patterns (retired: validated, stored, and run by nothing)
                "42",   // V42 provider_credentials (Arc G: sibling OUTBOUND keys; siblings only,
                        //     the primary stays on providers.credential_ref)
                "43",   // V43 per-member TPM ceiling (Arc G phase 4: provider_credentials.tpm_limit
                        //     plus providers.credential_tpm_limit for the composed primary - a
                        //     number, not a vocabulary; null means infinite headroom)
                "44",   // V44 usage_events.provider_credential_id (Arc G phase 4: which OUTBOUND
                        //     key paid. Named in full - api_key_id on this same row is the INBOUND
                        //     one. Nullable, never backfilled, not an FK: a ledger row keeps
                        //     naming the key that paid after that key is deleted)
                "45",   // V45 a key's own rows follow the key: limit rules and the allow-list row
                        //     re-homed from an authored deep home to the chain mirror, which is on
                        //     both walked paths by construction (the key door's admission rule)
                "46",   // V46 EXPLICIT allow_policy is never empty: CHECK on all four tables (review 8.21)
                "47",   // V47 control_version: the single-row counter behind control.changed (M-1)
                "48",   // V48 usage_events.origin / attempt_id / usage_provenance (September 2026
                        //     review, R1 + R2: a row says whether its cost is provider spend, which
                        //     attempt it settles, and whether its counts were observed or estimated)
                "49", "50", "51",   // V49 models.max_input / context_overflow (September 2026 review, the
                        //     token-counting round: context_window is the SHARED budget, a separate
                        //     input ceiling is declared and never derived, and whether the provider
                        //     refuses or truncates an over-ask is a property of the row)
                "52",   // V52 provider_dispatches (one row per physical provider send, retries included)
                        //     and usage_events.request_id / client_request_id (physical-attempt accounting)
                "53",   // V53 provider_dispatches outcome NOT_SENT: proven not to have left the gateway
                "54",   // V54 budget_trust / budget_counter_init / budget_fence_install: the durable half
                        //     of the budget fence (budget recovery design 4.1, phase 1)
                "55",   // V55 budget_trust activation_state / activation_id / activation_started_at: the epoch
                        //     activation protocol (phase 1 correction after the 15 September soak)
                "56",   // V56 budget_trust.activation_seq: the activation claim's fencing token
                "57",   // V57 quality-guarded routing: evidence, validators, epochs, policy versions (additive)
                "58",   // V58 quality-guarded routing: audit-lane jobs and drop tallies, the operator aux account
                "59",   // V59 quality review-07 repair: evaluated identity, served provenance, aux overrun fence
                "60",   // V60 quality review-10 repair: epoch optimistic lock, aux captured pricing identity
                "61",   // V61 budget_recovery_boundary: a restored / counter-lost tag never trusted at zero (P1)
                "62",   // V62 budget_recovery_scope membership: the restore hold decided by rows, not clocks (R46-1)
                "63",   // V63 budget_trust.fence_reason: why a tag is fenced (Step 3, B2)
                "64",   // V64 budget_held_inclusion: which held records an attestation included (Step 3, B3/B4)
                "65",   // V65 organizations.default_model + api_keys.resolution_omitted_model (16 Oct 2026)
                "66",   // V66 registry edit versions (dashboard branch cc6612f5; pinned at integration, 17 Oct 2026)
                "67",   // V67 decision_log feedback revision/state/operation: the revision-ordered projection (F4)
                "68",   // V68 models.accepted_response_models + provider_dispatches.reported_model (PF-AO-1, 20 Oct 2026)
                "69"    // V69 account session version: shared-state revocation
        );   // V31 the old limit columns become rules (concurrency stays: gauge, not counter)

        // The migrated schema serves the real path: exotic column types round-trip.
        Organization org = admin.createOrganization("boot-proof",
                new LimitSpec(100, 10_000, new BigDecimal("12.50"), 5, null));
        var issued = admin.issueKey(new KeySpec("boot-key", null, null, org.getId(), new LimitSpec(10, null, new BigDecimal("0.123456"), null, null), List.of("gpt-4o-mini", "claude-haiku-4-5"), null, KeyKind.SERVICE, null));

        IdentityBundle bundle = resolver.resolve(issued.rawKey()).orElseThrow();
        assertThat(bundle.active()).isTrue();
        assertThat(bundle.orgId()).isEqualTo(org.getId());
        // budgets live as RULES since the columns retired - same numbers, the only source
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation
                        .limitRuleId("key", "budget", issued.key().getId()))
                .orElseThrow().toDomain().budget()).isEqualByComparingTo("0.123456");
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation
                        .limitRuleId("org", "budget", org.getId()))
                .orElseThrow().toDomain().budget()).isEqualByComparingTo("12.50");
        // TEXT[] + the V11 allow_policy: a populated list resolves as the key level's EXPLICIT set.
        assertThat(bundle.keyAllow()).isEqualTo(new dev.pointsman.gateway.identity.AllowPolicy.Explicit(
                java.util.Set.of("gpt-4o-mini", "claude-haiku-4-5")));
        assertThat(issued.key().getLabel()).isEqualTo("boot-key");
        assertThat(issued.key().getCreatedAt()).isNotNull();                        // TIMESTAMPTZ

        // V3: the audited mutation above landed rows on the Flyway-created admin_audit_events (JSONB detail).
        Integer auditRows = jdbc.queryForObject(
                "select count(*) from admin_audit_events where target_id = ? and action = 'org.create'",
                Integer.class, org.getId().toString());
        assertThat(auditRows).isEqualTo(1);
    }

    @Test
    void v6ModelRegistrySchemaRoundTripsItsExoticColumnTypes() {
        // The registry's control-plane row exercises every V6 column type on the REAL migrated
        // schema: JSONB capabilities, TEXT[] aliases/patterns/tags, NUMERIC(12,6) prices,
        // TIMESTAMPTZ deprecation — if the entity and V6 disagree, validate already failed the boot.
        var openai = registryProviders.findByName("openai").orElseThrow();   // V7 backfilled it
        var row = new dev.pointsman.gateway.registry.admin.RegistryModel(openai.getId(), "gpt-boot-proof");
        row.setAliases(List.of("gpt-boot-proof-latest", "boot-proof"));
        row.setInputPer1k(new BigDecimal("0.000150"));
        row.setOutputPer1k(new BigDecimal("0.000600"));
        row.setContextWindow(128_000);
        row.setMaxOutput(16_384);
        row.setCapabilities(Map.of("vision", true, "tools", false));
        row.setFallbackModel("gpt-4o-mini");
        row.setEnabled(true);
        row.setDeprecatedAt(java.time.Instant.parse("2027-01-01T00:00:00Z"));
        row.setTags(List.of("boot", "proof"));
        registryModels.saveAndFlush(row);

        var back = registryModels.findByProviderIdAndModelId(openai.getId(), "gpt-boot-proof").orElseThrow();
        assertThat(back.getAliases()).containsExactly("gpt-boot-proof-latest", "boot-proof"); // TEXT[]
        assertThat(back.getInputPer1k()).isEqualByComparingTo("0.000150");                    // NUMERIC(12,6)
        assertThat(back.getOutputPer1k()).isEqualByComparingTo("0.000600");
        assertThat(back.getCapabilities()).containsEntry("vision", true)                      // JSONB
                                          .containsEntry("tools", false);
        assertThat(back.getDeprecatedAt()).isEqualTo("2027-01-01T00:00:00Z");                 // TIMESTAMPTZ
        assertThat(back.getTags()).containsExactly("boot", "proof");
        assertThat(back.isEnabled()).isTrue();

        // UNIQUE(provider_name, model_id) is live constraint-level truth on the migrated schema.
        assertThatThrownBy(() -> registryModels.saveAndFlush(
                new dev.pointsman.gateway.registry.admin.RegistryModel(openai.getId(), "gpt-boot-proof")))
                .isInstanceOf(DataIntegrityViolationException.class);

        // V6 seeded the single-row version counter at 0 — the not-yet-mutated baseline.
        assertThat(registryVersions.currentVersion()).contains(0L);

        // V7: the providers row round-trips its JSONB quirks + exotic columns, and the three code
        // providers were backfilled by the migration.
        var prov = new dev.pointsman.gateway.registry.admin.RegistryProvider("deepseek-boot", "openai_compatible");
        prov.setBaseUrl("https://api.deepseek.com");
        prov.setCredentialRef("env:DEEPSEEK_API_KEY");
        prov.setQuirks(Map.of("reasoningField", "reasoning_content", "maxTokensField", "max_tokens"));
        prov.setExtraHeaders(Map.of("X-Title", "pointsman"));
        prov.setTimeoutMs(30_000);
        registryProviders.saveAndFlush(prov);
        var backProv = registryProviders.findByName("deepseek-boot").orElseThrow();
        assertThat(backProv.getQuirks()).containsEntry("reasoningField", "reasoning_content");  // JSONB
        assertThat(backProv.getExtraHeaders()).containsEntry("X-Title", "pointsman");
        assertThat(backProv.getBaseUrl()).isEqualTo("https://api.deepseek.com");
        assertThat(registryProviders.findByName("openai")).isPresent();     // V7 backfill
        assertThat(registryProviders.findByName("anthropic")).isPresent();
        assertThat(registryProviders.findByName("ollama")).isPresent();
    }

    @Test
    void parentsWithLiveKeysCannotBeDeleted() {
        // FK ON DELETE RESTRICT is constraint-level schema truth that lives ONLY in V1 — the entities
        // carry no JPA associations, so Hibernate's ddl-auto schemas have no FKs and ddl-auto: validate
        // never checks them. Only the Flyway-migrated schema (this test's posture) can prove it: a
        // parent with live keys must be undeletable, so a key can never silently lose its chain.
        Organization org = admin.createOrganization("restrict-org", LimitSpec.NONE);
        var app = admin.createApp(org.getId(), "restrict-app", LimitSpec.NONE);
        var user = admin.createUser(null, app.getId(), "restrict@x.com", LimitSpec.NONE);
        admin.issueKey(new KeySpec("restrict-key", user.getId(), null, null, null, null, null, KeyKind.SERVICE, null));

        assertThatThrownBy(() -> orgs.deleteById(org.getId()))
                .as("org with live keys/apps/users must be undeletable")
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> apps.deleteById(app.getId()))
                .as("app with live users/keys must be undeletable")
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> users.deleteById(user.getId()))
                .as("user with live keys must be undeletable")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void v21DroppedModelLimitsAndDocumentedTheReservedWindowColumns() {
        // M-NO-MODEL-LIMITS: the dead column is GONE on the migrated schema (the record/bundle/service
        // pieces are compile-enforced; this pins the schema half).
        Integer modelLimitsCols = jdbc.queryForObject(
                "select count(*) from information_schema.columns "
                        + "where table_name = 'api_keys' and column_name = 'model_limits'",
                Integer.class);
        assertThat(modelLimitsCols).as("api_keys.model_limits must be dropped (V21)").isZero();

        // V32: the limit columns are GONE - rules are the one representation. The V21-era
        // reserved budget_window comment retired WITH the column; what this now pins is the
        // schema half of "no production path reads a limit column": there is nothing to read.
        for (String table : java.util.List.of("organizations", "apps", "users", "api_keys")) {
            Integer limitCols = jdbc.queryForObject(
                    "select count(*) from information_schema.columns where table_name = ? "
                            + "and column_name in ('rpm_limit', 'tpm_limit', 'max_budget', 'budget_window')",
                    Integer.class, table);
            assertThat(limitCols).as("%s limit columns must be dropped (V32)", table).isZero();
            Integer concurrencyCol = jdbc.queryForObject(
                    "select count(*) from information_schema.columns where table_name = ? "
                            + "and column_name = 'concurrency_limit'",
                    Integer.class, table);
            assertThat(concurrencyCol)
                    .as("%s.concurrency_limit STAYS - a gauge, no rule form by ruling", table)
                    .isEqualTo(1);
        }
    }

    /**
     * M-CHECK-IS-A-BACKSTOP, in two halves. The schema-provenance audit (2026-09-04) read all 55
     * migration constraints against the code that writes those tables and found three reachable
     * and unduplicated: the two key-policy vocabularies below, and the provider foreign key after
     * them. Every other constraint is duplicated by a door, an enum, a constructor, or a type - so
     * these are exactly the writes where a value H2 accepts and Postgres refuses could exist, and
     * the estate's H2 has never carried the rule.
     *
     * <p>What is asserted is that the bad value DOES NOT LAND, not which layer stopped it: today
     * the V11 CHECK refuses it, after the door fix the door does, and the pin passes either way.
     * The control write first proves the good value lands, so a refusal for an unrelated reason
     * cannot pass as this one.
     */
    @Test
    void aBadResolutionVocabularyNeverLandsOnTheMigratedSchema() {
        Organization org = admin.createOrganization("vocab-org", LimitSpec.NONE);
        var app = admin.createApp(org.getId(), "vocab-app", LimitSpec.NONE);
        var user = admin.createUser(null, app.getId(), "vocab@x.com", LimitSpec.NONE);
        UUID keyId = admin.issueKey(new KeySpec("vocab-key", user.getId(), null, null, null, null, null,
                KeyKind.SERVICE, null)).key().getId();

        // control: the legal values land
        admin.updateKeyPolicy(keyId, null, "reject", "substitute", null, null, null);
        assertThat(stored(keyId, "resolution_unknown_model")).isEqualTo("reject");
        assertThat(stored(keyId, "resolution_on_denied")).isEqualTo("substitute");

        assertThatThrownBy(() -> admin.updateKeyPolicy(keyId, null, "resolve-onyl", "substitute", null, null, null))
                .as("a misspelled unknown_model must be refused, by the door or by the V11 CHECK")
                .isInstanceOf(RuntimeException.class);
        assertThat(stored(keyId, "resolution_unknown_model"))
                .as("the refused write left the stored value alone").isEqualTo("reject");

        assertThatThrownBy(() -> admin.updateKeyPolicy(keyId, null, "reject", "substitue", null, null, null))
                .as("a misspelled on_denied must be refused, by the door or by the V11 CHECK")
                .isInstanceOf(RuntimeException.class);
        assertThat(stored(keyId, "resolution_on_denied"))
                .as("the refused write left the stored value alone").isEqualTo("substitute");
    }

    /**
     * Review finding 8.21, the constraint half. V11 constrained only the enum; a row with
     * allow_policy EXPLICIT and an empty allowed_models was storable by any writer that skipped the
     * door, and the tree composed it to the whole catalog. V46 adds CHECK (allow_policy <>
     * 'EXPLICIT' OR cardinality(allowed_models) > 0) on all four tables. Asserted the way the
     * vocabulary backstop is: the bad value does not land, the control value does.
     */
    @Test
    void anEmptyExplicitAllowListNeverLandsOnTheMigratedSchema() {
        Organization org = admin.createOrganization("empty-explicit-org", LimitSpec.NONE);
        var app = admin.createApp(org.getId(), "empty-explicit-app", LimitSpec.NONE);
        var user = admin.createUser(null, app.getId(), "empty-explicit@x.com", LimitSpec.NONE);
        UUID keyId = admin.issueKey(new KeySpec("empty-explicit-key", user.getId(), null, null, null,
                null, null, KeyKind.SERVICE, null)).key().getId();

        record Target(String table, UUID id) { }
        for (Target t : java.util.List.of(new Target("organizations", org.getId()),
                new Target("apps", app.getId()), new Target("users", user.getId()),
                new Target("api_keys", keyId))) {
            // control: an explicit list with a member lands
            jdbc.update("update " + t.table() + " set allow_policy = 'EXPLICIT', allowed_models = ARRAY['m-a'] where id = ?",
                    t.id());
            assertThat(jdbc.queryForObject("select cardinality(allowed_models) from " + t.table() + " where id = ?",
                    Integer.class, t.id())).isEqualTo(1);
            // the finding: EXPLICIT with nothing named must not land
            assertThatThrownBy(() -> jdbc.update("update " + t.table()
                    + " set allow_policy = 'EXPLICIT', allowed_models = ARRAY[]::text[] where id = ?", t.id()))
                    .as("%s: EXPLICIT with an empty list is refused by the schema", t.table())
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThatThrownBy(() -> jdbc.update("update " + t.table()
                    + " set allow_policy = 'EXPLICIT', allowed_models = NULL where id = ?", t.id()))
                    .as("%s: EXPLICIT with no list at all is refused by the schema", t.table())
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            // and INHERIT with no list is the ordinary shape
            jdbc.update("update " + t.table() + " set allow_policy = 'INHERIT', allowed_models = NULL where id = ?",
                    t.id());
        }
    }

    private String stored(UUID keyId, String column) {
        return jdbc.queryForObject("select " + column + " from api_keys where id = ?", String.class, keyId);
    }

    /**
     * M-FK-IS-THE-GUARD-AND-IT-IS-REAL. The provider delete door relies on the database for the
     * models foreign key by design: it catches the integrity violation and answers a conflict.
     * Its unit test mocks the repository to throw that exception, because H2 has no key to throw
     * it - so until now the mechanism was proven to handle an exception it had never received.
     * Here the real door meets the real key. The control half (delete succeeds once the model is
     * gone) proves the refusal was the key, not the code-backed rule two lines above it.
     */
    @Test
    void aProviderWithABoundModelIsRefusedByTheRealForeignKeyThroughTheRealDoor() {
        var provider = new dev.pointsman.gateway.registry.admin.RegistryProvider("fk-prov", "openai_compatible");
        provider.setBaseUrl("http://localhost:9/v1");
        provider.setCredentialRef("env:PATH");
        provider.setEnabled(true);
        provider = registryProviders.save(provider);
        var model = new dev.pointsman.gateway.registry.admin.RegistryModel(provider.getId(), "fk-model");
        model.setEnabled(true);
        model.setInputPer1k(java.math.BigDecimal.ONE);
        model.setOutputPer1k(java.math.BigDecimal.ONE);
        model = registryModels.save(model);
        UUID providerId = provider.getId();

        assertThatThrownBy(() -> providerAdmin.delete(providerId))
                .as("a provider with a bound model is refused by the migrated schema's FK, as a conflict")
                .isInstanceOf(dev.pointsman.gateway.tenancy.AdminException.class)
                .hasMessageContaining("still has bound models");
        assertThat(registryProviders.findById(providerId)).as("the refused delete left the row").isPresent();

        registryModels.delete(model);
        providerAdmin.delete(providerId);
        assertThat(registryProviders.findById(providerId)).as("with no bound model the same door deletes").isEmpty();

        // The door's successful delete bumps the registry version, and the sibling test pins V6's
        // seeded baseline of 0 in this same context; put the counter back so that pin keeps
        // meaning "the migration seeded 0", not "nothing in this class ran a door first".
        jdbc.update("update registry_version set version = 0");
    }
}
