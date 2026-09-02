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
                "45"    // V45 a key's own rows follow the key: limit rules and the allow-list row
                        //     re-homed from an authored deep home to the chain mirror, which is on
                        //     both walked paths by construction (the key door's admission rule)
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
}
