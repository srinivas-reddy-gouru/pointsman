package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.identity.KeyKind;

import dev.pointsman.gateway.identity.AllowPolicyKind;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProvider;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The T-1 builders (Section T): every decision-table case constructs its OWN registry state and
 * scope chain through these — no shared mutable fixtures across cases (the shared-named-H2
 * landmine rule, generalized). Registry state goes through the real repositories + an explicit
 * {@code ModelRegistry.reload()} (H2 has no pub/sub); scope chains go through the real
 * {@code IdentityAdminService} so every write-path rule (chain validation, policy derivation,
 * invalidation) is in the tested path.
 */
public final class PipelineFixtures {

    private PipelineFixtures() { }

    // ── RegistryFixture ────────────────────────────────────────────────────────

    /** Declarative model rows: {@code model("m").family("f").lifecycle(...).vision(true)...} */
    public static final class RegistryFixture {
        private final List<ModelSpec> specs = new ArrayList<>();

        public static RegistryFixture registry() {
            return new RegistryFixture();
        }

        public ModelSpec model(String id) {
            ModelSpec spec = new ModelSpec(this, id);
            specs.add(spec);
            return spec;
        }

        /** Writes the rows (replacing whatever a previous case left) and swaps the snapshot. */
        public void install(RegistryProviderRepository providers, RegistryModelRepository models,
                            ModelRegistry registry) {
            models.deleteAll();
            RegistryProvider openai = providers.findByName("openai")
                    .orElseGet(() -> providers.save(new RegistryProvider("openai", "openai")));
            for (ModelSpec spec : specs) {
                RegistryModel row = new RegistryModel(openai.getId(), spec.id);
                row.setEnabled(true);
                row.setInputPer1k(spec.inputPer1k);
                row.setOutputPer1k(spec.outputPer1k);
                row.setContextWindow(spec.contextWindow);
                row.setCapabilities(spec.capabilities());
                row.setLifecycle(spec.lifecycle);
                row.setSuccessorModel(spec.successor);
                row.setFallbackModel(spec.fallback);
                row.setFamily(spec.family);
                row.setAliases(spec.aliases.isEmpty() ? null : List.copyOf(spec.aliases));
                if (spec.lifecycle == Lifecycle.DEPRECATED) {
                    row.setRetirementDate(java.time.Instant.parse("2026-12-31T00:00:00Z"));
                }
                if (spec.deprecatedAt != null) {
                    row.setDeprecatedAt(spec.deprecatedAt);
                }
                models.save(row);
            }
            registry.reload();
        }
    }

    /** One model row's declarative shape. Defaults: ACTIVE, text-only, priced 1.0/1.0. */
    public static final class ModelSpec {
        private final RegistryFixture parent;
        final String id;
        Lifecycle lifecycle = Lifecycle.ACTIVE;
        String successor;
        String fallback;             // the explicit fallback_model edge (EXPLICIT rung 15)
        String family;
        String tier;                 // slice ②: the ladder's rung-3/4/5 attribute
        boolean vision;
        boolean tools;
        boolean serviceTiers;        // slice ② (REQ-S9-08): service_tier passthrough capability
        Instant deprecatedAt;        // slice ② (REQ-S10-03): RFC 9745 Deprecation value
        Integer contextWindow;
        String tokenEncoding;        // tokenizer mode: capabilities.token_encoding (null = none declared)
        BigDecimal inputPer1k = BigDecimal.ONE;
        BigDecimal outputPer1k = BigDecimal.ONE;
        final List<String> aliases = new ArrayList<>();

        private ModelSpec(RegistryFixture parent, String id) {
            this.parent = parent;
            this.id = id;
        }

        public ModelSpec lifecycle(Lifecycle lifecycle) { this.lifecycle = lifecycle; return this; }
        public ModelSpec successor(String successor)    { this.successor = successor; return this; }
        public ModelSpec fallback(String fallback)      { this.fallback = fallback; return this; }
        public ModelSpec family(String family)          { this.family = family; return this; }
        public ModelSpec tier(String tier)              { this.tier = tier; return this; }
        public ModelSpec vision(boolean vision)         { this.vision = vision; return this; }
        public ModelSpec tools(boolean tools)           { this.tools = tools; return this; }
        public ModelSpec serviceTiers(boolean st)       { this.serviceTiers = st; return this; }
        public ModelSpec deprecatedAt(Instant at)       { this.deprecatedAt = at; return this; }
        public ModelSpec context(int contextWindow)     { this.contextWindow = contextWindow; return this; }
        public ModelSpec encoding(String tokenEncoding) { this.tokenEncoding = tokenEncoding; return this; }
        public ModelSpec price(String inputPer1k, String outputPer1k) {
            this.inputPer1k = new BigDecimal(inputPer1k);
            this.outputPer1k = new BigDecimal(outputPer1k);
            return this;
        }
        public ModelSpec alias(String alias)            { this.aliases.add(alias); return this; }

        public ModelSpec model(String id) { return parent.model(id); }
        public RegistryFixture done()     { return parent; }

        Map<String, Object> capabilities() {
            Map<String, Object> caps = new LinkedHashMap<>();
            List<String> input = new ArrayList<>();
            input.add("text");
            if (vision) {
                input.add("image");
            }
            caps.put("input_modalities", input);
            List<String> features = new ArrayList<>();
            if (tools) {
                features.add("tools");
            }
            if (serviceTiers) {
                features.add("service_tiers");
            }
            if (!features.isEmpty()) {
                caps.put("features", features);
            }
            if (tier != null) {
                caps.put("tier", tier);
            }
            if (tokenEncoding != null) {
                caps.put("token_encoding", tokenEncoding);
            }
            return caps;
        }
    }

    // ── ScopeChainFixture ──────────────────────────────────────────────────────

    /** Declarative four-level chain: {@code chain().org(EXPLICIT, "a","b").user(INHERIT).key(...)}.
     *  Unset levels are ABSENT parents (≡ INHERIT). {@code issue()} returns the raw bearer key. */
    public static final class ScopeChainFixture {
        private Policy org;
        private Policy app;
        private Policy user;
        private Policy key;
        private String defaultModel;

        private record Policy(AllowPolicyKind kind, List<String> models) { }

        public static ScopeChainFixture chain() {
            return new ScopeChainFixture();
        }

        public ScopeChainFixture org(String... models)  { this.org = explicit(models); return this; }
        public ScopeChainFixture orgInherit()           { this.org = inherit(); return this; }
        public ScopeChainFixture app(String... models)  { this.app = explicit(models); return this; }
        public ScopeChainFixture appInherit()           { this.app = inherit(); return this; }
        public ScopeChainFixture user(String... models) { this.user = explicit(models); return this; }
        public ScopeChainFixture userInherit()          { this.user = inherit(); return this; }
        public ScopeChainFixture key(String... models)  { this.key = explicit(models); return this; }
        public ScopeChainFixture keyInherit()           { this.key = inherit(); return this; }
        public ScopeChainFixture defaultModel(String defaultModel) {
            this.defaultModel = defaultModel;
            return this;
        }

        private static Policy explicit(String... models) {
            return new Policy(AllowPolicyKind.EXPLICIT, List.of(models));
        }

        private static Policy inherit() {
            return new Policy(AllowPolicyKind.INHERIT, null);
        }

        /** Builds the chain through the REAL admin service and returns the raw bearer key. */
        public String issue(IdentityAdminService admin) {
            UUID orgId = null;
            UUID appId = null;
            UUID userId = null;
            if (org != null) {
                var organization = admin.createOrganization("org-" + UUID.randomUUID(),
                        IdentityAdminService.LimitSpec.NONE);
                orgId = organization.getId();
                applyPolicy(admin, IdentityAdminService.Level.ORG, orgId, org);
            }
            if (app != null) {
                var application = admin.createApp(orgId, "app-" + UUID.randomUUID(),
                        IdentityAdminService.LimitSpec.NONE);
                appId = application.getId();
                applyPolicy(admin, IdentityAdminService.Level.APP, appId, app);
            }
            if (user != null) {
                var endUser = admin.createUser(orgId, appId, "u-" + UUID.randomUUID() + "@t.io",
                        IdentityAdminService.LimitSpec.NONE);
                userId = endUser.getId();
                applyPolicy(admin, IdentityAdminService.Level.USER, userId, user);
            }
            var issued = admin.issueKey(new IdentityAdminService.KeySpec("case-key", userId, appId, orgId, IdentityAdminService.LimitSpec.NONE, key != null && key.kind() == AllowPolicyKind.EXPLICIT ? key.models() : null, null, defaultModel, KeyKind.SERVICE, null));
            return issued.rawKey();
        }

        private static void applyPolicy(IdentityAdminService admin, IdentityAdminService.Level level,
                                        UUID id, Policy policy) {
            if (policy.kind() == AllowPolicyKind.EXPLICIT) {
                admin.updateAllowPolicy(level, id, AllowPolicyKind.EXPLICIT, policy.models());
            }
            // INHERIT is the column default — nothing to write.
        }
    }
}
