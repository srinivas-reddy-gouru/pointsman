package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.cache.CacheProperties;
import dev.pointsman.gateway.cache.CacheThresholds;
import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.ExactMatchCache;
import dev.pointsman.gateway.config.PolicyServiceEndpoint;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.guardrail.GuardrailAuditor;
import dev.pointsman.gateway.guardrail.GuardrailService;
import dev.pointsman.gateway.ratelimit.AffordabilityFilter;
import dev.pointsman.gateway.ratelimit.RateLimitProperties;
import dev.pointsman.gateway.ratelimit.PlatformCeilingRules;
import dev.pointsman.gateway.core.limit.LimitAmount;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.FallbackLadder;
import dev.pointsman.gateway.routing.ResolutionPolicy;
import dev.pointsman.gateway.routing.bandit.ExplorationProperties;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P5a — the honest read surface: the four control domains' LIVE effective configuration, each
 * entry carrying its provenance ({@code source}) and the Phase-0 three-valued mutability column
 * ({@code boot} = constructor-bound, restart to change; {@code refreshable} = rebinds on the
 * operator's {@code POST /actuator/refresh}; {@code live} = read from the Environment per call).
 *
 * <p>The design law this serves: <b>no editable control that lies</b>. The UI renders these as
 * values with badges — editing exists only where the DB is truth (org/key limits, the registry).
 *
 * <p>{@code spring.*} is excluded wholesale; every key here is {@code pointsman.*} (the Phase-0 sweep
 * found nothing credential-adjacent in that namespace — pinned by test).
 *
 * <p><b>No entry declares a default of its own.</b> Every value here is read from the bean that
 * the behaviour reads - {@code TokenEstimator.defaultOutputTokens()}, not
 * {@code env.getProperty(key, Integer.class, 500)}. Those display fallbacks were a THIRD copy of
 * each default, after the {@code @Value} literal and the shipped yaml line, and eight of the
 * twelve had already drifted away from the real value. Seven were invisible only because a yaml
 * line happened to set the key, which made deleting a redundant-looking yaml line a trap; one,
 * {@code ratelimit.tpm.default-output-estimate}, was live wrong - the page said 500 while the
 * gateway reserved 512. Reading the live holder makes the whole class impossible rather than
 * currently correct, and {@code ControlEffectiveDefaultsTest} pins the mechanism's absence.
 *
 * <p>The three boot-captured platform ceilings read the immutable synthesized rules, with
 * {@code runtime-holder} source rather than current property-source provenance. Their loaded
 * windows and absent-rule semantics are reported; concurrent admission remains a separate mutable read.
 *
 * <p><b>Source detection for other entries is best-effort.</b> The property-source walk classifies: spring-cloud's
 * writable {@code manager} source (what {@code POST /actuator/env} writes) → {@code env-override};
 * {@code applicationConfig} resources → {@code yaml}; system env/properties and any other
 * explicit source → {@code env-override}; found nowhere → {@code default}. OS-env relaxed
 * bindings ({@code POINTSMAN_CACHE_…}) are matched through the SystemEnvironmentPropertySource's own
 * relaxed-name handling — good, not exhaustive; a miss reports {@code default}, never a wrong
 * value (values always come from the beans/Environment, not the walk).
 */
@Service
public class ControlEffectiveService {

    public record Entry(String key, Object value, String source, String mutability, String description) { }

    public record EffectiveConfig(List<Entry> routing, List<Entry> guardrails,
                                  List<Entry> budgets, List<Entry> cache) { }

    /** The wire shape for a model group — explicit snake_case, never the raw record. */
    public record GroupDto(String strategy,
                           List<CandidateDto> candidates,
                           @JsonProperty("downgrade_to") String downgradeTo,
                           String when,
                           String description,
                           @JsonProperty("learned_weights") Boolean learnedWeights,
                           @JsonProperty("session_affinity") Boolean sessionAffinity,
                           /* what a strategy: bandit group optimises (balanced | cost); null for any other strategy */
                           String objective) { }

    public record CandidateDto(String provider, String model, Integer weight) { }

    private final RoutingProperties routing;
    private final RateLimitProperties rateLimit;
    private final PlatformCeilingRules platformCeiling;
    private final CacheProperties cache;
    private final CacheThresholds thresholds;
    private final ExplorationProperties exploration;
    private final Environment env;
    // The live holders. Each of these is read for exactly one reason: it owns a value this
    // projection used to restate. Never call through them for behaviour.
    private final RoutingStrategyRegistry strategies;
    private final CooldownCache cooldown;
    private final dev.pointsman.gateway.routing.ProviderHealthRegistry providerHealth;
    private final FallbackLadder ladder;
    private final PolicyServiceEndpoint policyEndpoint;
    private final GuardrailService guardrailService;
    private final GuardrailAuditor guardrailAuditor;
    private final TokenEstimator tokenEstimator;
    private final AffordabilityFilter affordability;
    private final ExactMatchCache exactCache;
    /** THE chain's beans — stage/order/enabled/mode come from here, so the flow page renders
     *  the sequence the pipeline actually walks (a rule added or reordered appears automatically). */
    private final List<dev.pointsman.gateway.guardrail.Guardrail> guardrailBeans;
    /** The Jev strategy's bound properties - a bean ONLY while {@code pointsman.jev.enabled=true}
     *  (its configuration class is conditional), so the projection reads presence through the
     *  provider and never binds a default of its own. No credential or endpoint is projected. */
    private final org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.routing.jev.JevProperties> jev;

    /** P5b: live guardrail DB-truth — the effective endpoint must show CURRENT values, not boot. */
    private final dev.pointsman.gateway.guardrail.settings.GuardrailSettings guardrailSettings;
    private final dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings guardrailTenant;
    private final dev.pointsman.gateway.guardrail.settings.GuardrailResolver guardrailResolver;

    // The five per-rule *Properties deps are GONE (the projection stops guessing): each rule's
    // boot values now arrive through its own declared descriptors, so this service no longer
    // knows any guardrail's configuration shape.
    public ControlEffectiveService(RoutingProperties routing, RateLimitProperties rateLimit,
                                   PlatformCeilingRules platformCeiling,
                                   CacheProperties cache, CacheThresholds thresholds,
                                   ExplorationProperties exploration,
                                   Environment env,
                                   RoutingStrategyRegistry strategies,
                                   CooldownCache cooldown,
                                   dev.pointsman.gateway.routing.ProviderHealthRegistry providerHealth,
                                   FallbackLadder ladder,
                                   PolicyServiceEndpoint policyEndpoint,
                                   GuardrailService guardrailService,
                                   GuardrailAuditor guardrailAuditor,
                                   TokenEstimator tokenEstimator,
                                   AffordabilityFilter affordability,
                                   ExactMatchCache exactCache,
                                   List<dev.pointsman.gateway.guardrail.Guardrail> guardrailBeans,
                                   dev.pointsman.gateway.guardrail.settings.GuardrailSettings guardrailSettings,
                                   dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings guardrailTenant,
                                   dev.pointsman.gateway.guardrail.settings.GuardrailResolver guardrailResolver,
                                   org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.routing.jev.JevProperties> jev) {
        this.jev = jev;
        this.routing = routing;
        this.rateLimit = rateLimit;
        this.platformCeiling = platformCeiling;
        this.cache = cache;
        this.thresholds = thresholds;
        this.exploration = exploration;
        this.env = env;
        this.strategies = strategies;
        this.cooldown = cooldown;
        this.providerHealth = providerHealth;
        this.ladder = ladder;
        this.policyEndpoint = policyEndpoint;
        this.guardrailService = guardrailService;
        this.guardrailAuditor = guardrailAuditor;
        this.tokenEstimator = tokenEstimator;
        this.affordability = affordability;
        this.exactCache = exactCache;
        this.guardrailBeans = guardrailBeans;
        this.guardrailSettings = guardrailSettings;
        this.guardrailTenant = guardrailTenant;
        this.guardrailResolver = guardrailResolver;
    }

    public EffectiveConfig collect() {
        return new EffectiveConfig(routingBlock(), guardrailsBlock(), budgetsBlock(), cacheBlock());
    }

    // ── routing ────────────────────────────────────────────────────────────────

    private List<Entry> routingBlock() {
        List<Entry> out = new ArrayList<>();
        out.add(entry("pointsman.routing.default-strategy",
                strategies.defaultStrategyName(), "refreshable",
                "strategy used when a group names none - rebinds on operator refresh"));
        Map<String, RoutingProperties.ModelGroup> groups = routing.groups();
        if (groups != null) {
            for (var g : groups.entrySet()) {
                out.add(entry("pointsman.routing.groups." + g.getKey(), toDto(g.getValue()), "boot",
                        "model group - the strategy ladder's unit of routing"));
            }
        }
        out.add(entry("pointsman.routing.smart-routing-enabled", routing.smartRoutingEnabled(), "boot",
                "blank-model requests route by tier (default/balanced/quality)"));
        out.add(entry("pointsman.routing.provider-limits",
                routing.providerLimits() == null ? Map.of() : routing.providerLimits(), "boot",
                "outbound capacity thresholds per provider (ProviderHealthRegistry)"));
        out.add(entry("pointsman.routing.capacity-threshold",
                providerHealth.capacityThreshold(), "boot",
                "fraction of a declared provider limit filled before the provider counts as at capacity"));
        out.add(entry("pointsman.routing.cooldown-seconds",
                cooldown.cooldownSeconds(), "boot",
                "provider bench time after repeated failures"));
        out.add(entry("pointsman.fallback.max-attempts",
                ladder.maxAttempts(), "boot",
                "fallback ladder walk bound per request"));
        out.add(entry("pointsman.fallback.allow-tier-up",
                ladder.allowTierUp(), "boot",
                "may the ladder escalate to a pricier tier"));
        out.add(entry("pointsman.fallback.allow-tier-down", ladder.allowTierDown(), "boot", "may the ladder use a lower fallback tier"));
        out.add(entry("pointsman.routing.default-tier", routing.defaultTier(), "boot", "cost/default tier group mapping"));
        out.add(entry("pointsman.routing.balanced-tier", routing.balancedTier(), "boot", "balanced tier group mapping"));
        out.add(entry("pointsman.routing.quality-tier", routing.qualityTier(), "boot", "quality tier group mapping"));
        // The one key with no bean to read: the value is parsed into a field on the request
        // controller, which an admin projection has no business holding. The default it parses
        // against lives once, on the enum, and this reads the same constant through the same
        // parse - so there is still exactly one literal, and it is not here.
        out.add(entry("pointsman.resolution.unknown-model",
                ResolutionPolicy.UnknownModel.parse(
                        env.getProperty("pointsman.resolution.unknown-model"),
                        ResolutionPolicy.UnknownModel.DEFAULT).wireName(), "boot",
                "what an unknown model name resolves to"));
        // The other two resolution settings and learn-from-direct (16 Oct 2026): read from the beans that apply them,
        // so this page reports what requests get, not a second parse of configuration.
        var admission = admissionProvider == null ? null : admissionProvider.getIfAvailable();
        if (admission != null) {
            out.add(entry("pointsman.resolution.on-denied", admission.gatewayResolution().onDenied().wireName(), "boot",
                    "what a request for a model outside the key's allowed set gets"));
            out.add(entry("pointsman.resolution.omitted-model", admission.gatewayResolution().omittedModel().wireName(),
                    "boot", "what a request that names no model gets: route (fail safe) or refuse (fail fast); a key may override it"));
        }
        var direct = directLearningProvider == null ? null : directLearningProvider.getIfAvailable();
        if (direct != null) {
            out.add(entry("pointsman.bandit.learn-from-direct", direct.mode(), "boot",
                    "whether a request naming one model teaches the bandit groups holding it (cost and success, never quality)"));
        }
        out.add(entry("pointsman.bandit.policy-service-url",
                policyEndpoint.banditUrl(), "boot",
                "the Thompson-sampling sidecar - 50ms budget, fail-static to yaml weights"));
        out.add(entry("pointsman.bandit.exploration.floor", exploration.floor(), "boot",
                "ε floor - a drifted arm is never permanently abandoned"));
        // Which strategy NAMES have a bean behind them right now. A canonical name reported
        // unregistered is legal config whose feature flag is off (bandit, lints, jev) - the
        // dashboard says "switched off" for those and reserves "not a rule" for a real typo.
        // Names only: the registry's bean set and the closed vocabulary, nothing from a request.
        Map<String, String> availability = new java.util.TreeMap<>();
        for (String name : dev.pointsman.gateway.routing.strategy.RoutingStrategies.canonicalNames()) {
            availability.put(name, strategies.registeredNames().contains(name) ? "registered" : "unregistered");
        }
        out.add(entry("pointsman.routing.strategy-availability", availability, "boot",
                "strategy names with a wired bean; an unregistered canonical name is a feature flag that is off, not a typo"));
        dev.pointsman.gateway.routing.jev.JevProperties jevProperties = jev.getIfAvailable();
        boolean jevEnabled = jevProperties != null && jevProperties.enabled();
        out.add(entry("pointsman.jev.enabled", jevEnabled, "boot",
                "external task classification (Jev): off creates no client and no strategy bean; on exports accepted conversation text to the configured endpoint for allowed tenants"));
        if (jevEnabled) {
            // What an operator needs to read a decision's provenance back to policy. The API key
            // and endpoint are deliberately NOT here; the tenant allowlist is a count, not the ids.
            out.add(entry("pointsman.jev.model", jevProperties.model(), "boot", "pinned classifier model version"));
            out.add(entry("pointsman.jev.question-version", dev.pointsman.gateway.routing.jev.JevProtocol.QUESTION_VERSION, "boot",
                    "the task question contract this build sends"));
            out.add(entry("pointsman.jev.ranking-version",
                    dev.pointsman.gateway.routing.jev.JevStrategy.rankingVersion(jevProperties.taskModels()), "boot",
                    "digest of the task-to-model ranking in force; rides every Jev decision event"));
            out.add(entry("pointsman.jev.task-models", jevProperties.taskModels(), "boot",
                    "operator ranking per task; applied only within the request's already-eligible candidates"));
            out.add(entry("pointsman.jev.allowed-tenant-count", jevProperties.allowedTenants().size(), "boot",
                    "how many tenants opted in to remote classification (ids are not projected)"));
        }
        // honest legacy: these survive ONLY as RegistrySeed's cold-boot snapshot patterns
        out.add(entry("pointsman.routing.default-provider",
                routing.defaultProvider() == null ? "-" : routing.defaultProvider(), "boot",
                "cold-boot seed patterns - not live routing (the registry routes)"));
        out.add(entry("pointsman.routing.rules",
                routing.rules() == null ? List.of() : routing.rules(), "boot",
                "cold-boot seed patterns - not live routing (the registry routes)"));
        return out;
    }

    /** Package-private for its pin: objective is a bandit property, so any other strategy reports none. */
    static GroupDto toDto(RoutingProperties.ModelGroup g) {
        List<CandidateDto> candidates = g.candidates() == null ? List.of()
                : g.candidates().stream().map(c -> new CandidateDto(c.provider(), c.model(), c.weight())).toList();
        return new GroupDto(g.strategy(), candidates, g.downgradeTo(), g.when(), g.description(),
                g.learnedWeights(), g.sessionAffinity(),
                "bandit".equals(g.strategy()) ? g.objectiveOrDefault() : null);
    }

    // ── guardrails ─────────────────────────────────────────────────────────────

    private List<Entry> guardrailsBlock() {
        List<Entry> out = new ArrayList<>();
        out.add(entry("pointsman.guardrails.enabled",
                guardrailService.globallyEnabled(), "boot",
                "the whole chain's master switch"));
        out.add(entry("pointsman.guardrails.allow-request-override",
                guardrailService.requestOverrideAllowed(), "boot",
                "may a request header skip named rules (off = never)"));
        out.add(entry("pointsman.guardrails.audit-sample-rate",
                guardrailAuditor.sampleRate(), "boot",
                "share of guardrail verdicts written to the audit log"));
        // the rules, FROM THE CHAIN'S BEANS in the chain's own sequence: INPUT stage first,
        // then OUTPUT, each ascending by order() — exactly GuardrailService.sortedFor's walk.
        // The flow page renders this sequence verbatim; sorting by anything else makes the
        // diagram lie about what runs (M-CHAIN-ORDER's target).
        List<dev.pointsman.gateway.guardrail.Guardrail> ordered = guardrailBeans.stream()
                .sorted(java.util.Comparator
                        .comparing((dev.pointsman.gateway.guardrail.Guardrail g) ->
                                g.stages().contains(dev.pointsman.gateway.guardrail.Stage.INPUT) ? 0 : 1)
                        .thenComparingInt(dev.pointsman.gateway.guardrail.Guardrail::order))
                .toList();
        for (dev.pointsman.gateway.guardrail.Guardrail g : ordered) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("enabled", g.enabled());
            value.put("mode", g.mode().name().toLowerCase(java.util.Locale.ROOT));
            value.put("stage", g.stages().contains(dev.pointsman.gateway.guardrail.Stage.INPUT) ? "input" : "output");
            // UX-1: the HONEST projection — a both-stage rule carries both values. The legacy
            // single `stage` above collapses both-stage rules to "input" (the audit's lying-diagram
            // finding); it stays untouched so the current page keeps compiling, and dies with the
            // page in UX-2 — never before.
            java.util.List<String> stages = new java.util.ArrayList<>(2);
            if (g.stages().contains(dev.pointsman.gateway.guardrail.Stage.INPUT)) stages.add("input");
            if (g.stages().contains(dev.pointsman.gateway.guardrail.Stage.OUTPUT)) stages.add("output");
            value.put("stages", stages);
            value.put("order", g.order());
            value.putAll(ruleParams(g.name()));
            // UX-4: stored values for DECLARED non-secret params (settings row first, env second,
            // null = "gateway default in effect, value not known here" - never fabricated). Secret
            // values are NEVER serialized; their descriptor carries presence only.
            java.util.List<dev.pointsman.gateway.guardrail.ParamDescriptor> descriptors =
                    new java.util.ArrayList<>(g.paramDescriptors());
            // the cross-cutting per-rule operator override (GR-1) - uniform, live, global-only
            descriptors.add(dev.pointsman.gateway.guardrail.ParamDescriptor.bool("fail_open_on_error"));
            Map<String, Object> stored = guardrailSettings.rawParams(g.name());
            for (dev.pointsman.gateway.guardrail.ParamDescriptor d : descriptors) {
                if (d.secret() || value.containsKey(d.name())) {
                    continue;   // secrets never echo; hand-served v0.1 values stay authoritative
                }
                Object v = stored.get(d.name());
                if (v == null) {
                    v = env.getProperty("pointsman.guardrails.rules." + g.name() + "." + d.name());
                }
                if (v != null) {
                    value.put(d.name(), v);
                }
            }
            value.put("param_descriptors", descriptors.stream().map(d -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", d.name());
                m.put("shape", d.shape().name().toLowerCase(java.util.Locale.ROOT));
                if (d.members() != null) m.put("members", d.members());
                if (d.min() != null) m.put("min", d.min());
                if (d.max() != null) m.put("max", d.max());
                m.put("class", d.clazz().name().toLowerCase(java.util.Locale.ROOT));
                m.put("clamp", d.clamp().name().toLowerCase(java.util.Locale.ROOT));
                m.put("secret", d.secret());
                if (d.present() != null) m.put("present", d.present());
                return m;
            }).toList());
            // P5b: the rule's cheap facets are DB-editable → live; enabled/mode already read the
            // snapshot via g.enabled()/g.mode(). The two regex rules mark their patterns boot
            // (M-REGEX-BADGED): editable where safe, badged where not.
            out.add(entry("pointsman.guardrails.rules." + g.name(), value, "live", ruleDescription(g.name())));
        }
        return out;
    }

    /**
     * Rule params, DRIVEN BY THE RULES' OWN DECLARATIONS - the projection stops guessing. This
     * was a switch over rule names supplying each rule's global values by hand, and it was the
     * SECOND such switch: the clamping loop below was made descriptor-driven earlier, but this
     * one fed it, the three count rules were absent, and the loop had nothing to clamp for them.
     * Two screens, two answers - the defect the descriptors exist to prevent, one layer down.
     *
     * <p>Now each descriptor carries its param's boot default BY REFERENCE to the read path's own
     * fallback field (see {@link dev.pointsman.gateway.guardrail.ParamDescriptor}), and this method is a
     * loop: LIVE params read the snapshot through the accessor the default's runtime type names -
     * the same accessor the rule's read path uses, matching by construction; BOOT params serve
     * their captured value plus a {@code <name>_source} marker so the UI badges them read-only
     * (the {@code patterns_source} precedent, generalized from two hand-known rules to the
     * declared class). Secrets never echo; a param with no declared default serves nothing - the
     * safe posture, never a guess. A rule this method has never heard of appears the day it
     * lands, with no edit here.
     */
    private Map<String, Object> ruleParams(String name) {
        Map<String, Object> p = new LinkedHashMap<>();
        for (dev.pointsman.gateway.guardrail.ParamDescriptor d : descriptorsFor(name)) {
            Object def = d.defaultValue();
            if (d.secret() || def == null) {
                continue;
            }
            if (d.clazz() == dev.pointsman.gateway.guardrail.ParamDescriptor.Clazz.BOOT) {
                p.put(d.name(), def);
                p.put(d.name() + "_source", "gateway-config");
                continue;
            }
            p.put(d.name(), switch (def) {
                case Integer i -> guardrailSettings.intParam(name, d.name(), i);
                case Boolean b -> guardrailSettings.boolParam(name, d.name(), b);
                case String s -> guardrailSettings.stringParam(name, d.name(), s);
                case java.util.Collection<?> c -> List.copyOf(guardrailSettings.stringSetParam(
                        name, d.name(), c.stream().map(String::valueOf).collect(
                                java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new))));
                default -> def;
            });
        }
        return p;
    }

    private static String ruleDescription(String name) {
        return switch (name) {
            case "blocked-pattern" -> "request body regex denylist";
            case "response-blocked-pattern" -> "response body regex denylist";
            case "pii" -> "PII on requests - opt-in, shadow-first (engine: regex default | presidio via "
                    + "pointsman.guardrails.pii.engine; presidio down under ENFORCE fails closed)";
            case "response-pii" -> "PII on responses - opt-in, shadow-first (same engine switch as pii)";
            case "secrets" -> "API-key/token shapes in prompts (the paste-a-secret accident)";
            case "prompt-injection-heuristic" -> "rule-based injection tells - heuristic, monitor-first";
            case "max-messages" -> "conversation length ceiling";
            case "max-response-tokens" -> "response token ceiling - lower is stricter; 0 blocks all responses (strictest, NOT uncapped); default 32768";
            // GR-3 Pack 1 (all opt-in, enabled:false — Ruling G-C)
            case "contains" -> "word list over the full conversation (any/all/none; not inverts)";
            case "char-count" -> "conversation character count within [min, max]";
            case "word-count" -> "conversation word count within [min, max]";
            case "sentence-count" -> "conversation sentence count within [min, max]";
            case "ends-with" -> "last message must (not) end with a suffix";
            case "case-check" -> "uniformly upper/lower-case prompt detector (not inverts)";
            // GR-3 Pack 2 (all opt-in, enabled:false — Ruling G-C)
            case "not-null" -> "response content must be non-empty";
            case "json-keys" -> "response JSON top-level keys (any/all/none; fence-aware; not inverts)";
            case "contains-code" -> "response must (not) contain a fenced code block (language-narrowable)";
            case "json-schema" -> "response JSON validates against the boot-compiled schema (draft 2020-12, fence-aware)";
            case "valid-urls" -> "URLs in the response must parse and DNS-resolve (NO http probing - budgeted, capped)";
            // GR-3 Pack 3, the mutators (opt-in, enabled:false — Ruling G-C; disclosure rides GR-2)
            case "regex-replace" -> "rewrite prompt text by operator regex (counted, disclosed as transformed)";
            case "add-prefix" -> "prepend operator content (system message or first-user prefix; disclosed)";
            // GR-4, the external seam (opt-in, enabled:false — Ruling G-C)
            case "webhook" -> "BYO external check: POST content to an operator URL, act on the verdict (timeout-bounded; "
                    + "ENFORCE fails closed on outage; NOTE: enforce on OUTPUT buffers streams - matched stream:true "
                    + "traffic is buffer-and-replayed, not streamed live - the price of an enforceable output verdict)";
            case "log" -> "fire the payload at a log URL - MONITOR-only by contract, never affects traffic";
            // GR-6 partner pack (opt-in, enabled:false — Ruling G-C; MONITOR-first rollout)
            case "openai-moderation" -> "OpenAI moderation verdicts (categories narrowable; monitor-first; enforce on OUTPUT buffers streams)";
            case "mistral-moderation" -> "Mistral moderation verdicts (any-category-true; categories narrowable; monitor-first; enforce on OUTPUT buffers streams)";
            case "azure-content-safety" -> "Azure Content Safety: severity-vs-threshold verdicts + Prompt Shield on INPUT "
                    + "(two checks, one client; categories narrowable; monitor-first; enforce on OUTPUT buffers streams)";
            default -> "a guardrail rule";
        };
    }

    /** stable field order for the UI (enabled, mode, then params). */
    private static Map<String, Object> ruleMap(Map<String, Object> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (m.containsKey("enabled")) out.put("enabled", m.get("enabled"));
        if (m.containsKey("mode"))    out.put("mode", m.get("mode"));
        for (var e : m.entrySet()) {
            out.putIfAbsent(e.getKey(), e.getValue());
        }
        return out;
    }

    // ── budgets & limits ───────────────────────────────────────────────────────

    private List<Entry> budgetsBlock() {
        List<Entry> out = new ArrayList<>();
        // Mutable configuration is not necessarily the policy consumed by admission.
        // The three platform rules below are captured once; concurrency reads this bean per admit.
        out.add(entry("pointsman.ratelimit.strategy", rateLimit.getStrategy(), "refreshable",
                "RPM/TPM window strategy (budget is always fixed-window)"));
        out.add(entry("pointsman.ratelimit.rpm-window-millis", rateLimit.getRpmWindowMillis(), "refreshable",
                "configured rate-counter window; loaded gateway-wide rules report their own window"));
        out.add(entry("pointsman.ratelimit.tpm-window-millis", rateLimit.getTpmWindowMillis(), "refreshable",
                "configured token-counter window; loaded gateway-wide rules report their own window"));
        out.add(entry("pointsman.ratelimit.budget-window-millis", rateLimit.getBudgetWindowMillis(), "refreshable",
                "configured spend reset window; loaded gateway-wide rules report their own window"));
        out.add(loadedCeiling("pointsman.ratelimit.global-rpm", LimitAmount.REQUESTS, "Gateway-wide RPM ceiling"));
        out.add(loadedCeiling("pointsman.ratelimit.global-tpm", LimitAmount.TOKENS, "Gateway-wide TPM ceiling"));
        out.add(loadedCeiling("pointsman.ratelimit.global-budget-micros", LimitAmount.COST,
                "Gateway-wide spend ceiling in micro-dollars"));
        out.add(entry("pointsman.ratelimit.global-concurrency", rateLimit.getGlobalConcurrency(), "refreshable",
                "Gateway-wide in-flight ceiling shared across organizations - null means uncapped; "
                        + "non-positive adds no global scope. Admission reads the mutable property, separately from captured platform rules."));
        // The number TPM admission actually reserves with. This entry displayed 500 for as long
        // as it existed while the estimator reserved 512, because the key is in no shipped yaml
        // and the display's own fallback was the only value it could find.
        out.add(entry("pointsman.ratelimit.tpm.default-output-estimate",
                tokenEstimator.defaultOutputTokens(), "boot",
                "assumed output tokens for TPM admission when max_tokens is absent"));
        out.add(entry("pointsman.budget.image-estimate-multiplier",
                affordability.imageMultiplier(), "boot",
                "pre-admission cost multiplier for image inputs"));
        return out;
    }

    /** Project exactly the immutable rules appended by LimitRuleEngine; never resynthesize
     *  from mutable properties here. Absence means no loaded ceiling, including boot zero/negative. */
    private Entry loadedCeiling(String key, LimitAmount amount, String label) {
        LimitRule loaded = platformCeiling.rules().stream()
                .filter(rule -> rule.amount() == amount).findFirst().orElse(null);
        Long value = loaded == null ? null : (amount == LimitAmount.COST
                ? loaded.budget().movePointRight(6) : loaded.budget()).longValueExact();
        String window = "no rule synthesized at startup";
        if (loaded != null) {
            var w = loaded.window();
            window = "loaded rule window: " + w.kind().name().toLowerCase(java.util.Locale.ROOT)
                    + " " + w.count() + " " + w.unit().name().toLowerCase(java.util.Locale.ROOT)
                    + (w.count() == 1 ? "" : "s");
            if (w.anchor() != null) {
                window += ", reset " + w.anchor().resetTime() + " " + w.anchor().zone();
                if (w.anchor().dayOfPeriod() != null) window += ", day " + w.anchor().dayOfPeriod();
            }
        }
        return new Entry(key, value, "runtime-holder", "boot", label
                + " shared across organizations - null means uncapped by this loaded rule; "
                + window + "; restart required to change. Loaded policy is not traffic/enforcement verification.");
    }

    // ── cache ──────────────────────────────────────────────────────────────────

    private List<Entry> cacheBlock() {
        List<Entry> out = new ArrayList<>();
        out.add(entry("pointsman.cache.enabled", cache.enabled(), "boot",
                "the two-tier semantic cache master switch"));
        out.add(entry("pointsman.cache.model-key", cache.modelKey(), "boot",
                "cache identity per exact model or per family"));
        out.add(entry("pointsman.cache.version", cache.version(), "boot",
                "the key salt - bump to invalidate everything at once"));
        out.add(entry("pointsman.cache.min-prompt-chars", cache.minPromptChars(), "boot",
                "prompts shorter than this never cache (too ambiguous)"));
        out.add(entry("pointsman.cache.l1.max-size", cache.l1().maxSize(), "boot",
                "L1 (in-process, exact) entry ceiling"));
        out.add(entry("pointsman.cache.l1.max-weight-bytes", cache.l1().maxWeightBytes(), "boot",
                "configured estimated-payload ceiling in bytes; effective budget including max-size = "
                        + cache.l1().effectiveMaxWeightBytes() + " bytes"));
        out.add(entry("pointsman.cache.l1.min-entry-weight-bytes", cache.l1().minEntryWeightBytes(), "boot",
                "minimum weight per entry; max-size times this bounds the effective budget"));
        out.add(entry("pointsman.cache.l1.entry-overhead-bytes", cache.l1().entryOverheadBytes(), "boot",
                "estimated metadata overhead per entry, in addition to UTF-16 payload"));
        out.add(entry("pointsman.cache.l1.ttl-minutes", cache.l1().ttlMinutes(), "boot",
                "L1 entry lifetime"));
        out.add(entry("pointsman.cache.l2.ttl-hours", cache.l2().ttlHours(), "boot",
                "L2 (semantic) entry lifetime - per-model overrides may differ"));
        // THE live one: read through CacheThresholds (the Environment, per call) — the value an
        // operator retunes at runtime via the documented actuator flow. Serving the bound yaml
        // default here would be the exact lie this endpoint exists to kill (M-STALE-EFFECTIVE).
        out.add(entry("pointsman.cache.modalities.text.threshold", thresholds.thresholdFor(Modality.TEXT), "live",
                "L2 cosine match floor - tunable at runtime via the operator's actuator flow"));
        out.add(entry("pointsman.cache.model-ttl-hours",
                cache.modelTtlHours() == null ? Map.of() : cache.modelTtlHours(), "boot",
                "per-model L2 lifetime overrides (volatile models cache briefly)"));
        out.add(entry("pointsman.cache.refresh-on-hit",
                exactCache.refreshOnHit(), "boot",
                "does a hit extend the entry's life"));
        var context=contextPolicy==null?null:contextPolicy.getIfAvailable();
        var temperature=temperaturePolicy==null?null:temperaturePolicy.getIfAvailable();
        var verify=verifier==null?null:verifier.getIfAvailable();
        out.add(entry("pointsman.cache.context-mode",context==null?null:context.effectiveMode(null).name(),"live","actual global context policy; per-request override may differ; deployment/API managed"));
        out.add(entry("pointsman.cache.temperature-mode",temperature==null?null:temperature.effectiveMode(null).name(),"live","actual global temperature policy; generation identity stays in cache keys; deployment/API managed"));
        out.add(entry("pointsman.cache.verification",verify==null?null:verify.getClass().getSimpleName(),"boot","actual verifier implementation, not a correctness probability"));
        return out;
    }

    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.cache.ContextCachePolicy> contextPolicy;
    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.cache.TemperatureCachePolicy> temperaturePolicy;
    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.cache.verify.HitVerifier> verifier;
    @org.springframework.beans.factory.annotation.Autowired
    void cacheReadHolders(org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.cache.ContextCachePolicy> context,
                          org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.cache.TemperatureCachePolicy> temperature,
                          org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.cache.verify.HitVerifier> verifier) {
        this.contextPolicy=context;this.temperaturePolicy=temperature;this.verifier=verifier;
    }

    // ── P5c: the tenant view (global floor → tenant override → effective, per rule) ──

    public record FacetView(boolean enabled, String mode, Map<String, Object> params) { }

    public record TenantRuleView(String rule, String stage, int order, String tenant_policy,
                                 FacetView global, FacetView tenant, FacetView effective,
                                 @JsonProperty("patterns_source") String patternsSource) { }

    /** For one org: each rule's global floor, the org's raw override (or null), and the clamped
     *  effective — computed through the SAME resolver the eval loop uses (one source of truth). */
    public List<TenantRuleView> tenantGuardrails(String orgId) {
        List<dev.pointsman.gateway.guardrail.Guardrail> ordered = guardrailBeans.stream()
                .sorted(java.util.Comparator
                        .comparing((dev.pointsman.gateway.guardrail.Guardrail g) ->
                                g.stages().contains(dev.pointsman.gateway.guardrail.Stage.INPUT) ? 0 : 1)
                        .thenComparingInt(dev.pointsman.gateway.guardrail.Guardrail::order))
                .toList();
        List<TenantRuleView> out = new ArrayList<>();
        for (dev.pointsman.gateway.guardrail.Guardrail g : ordered) {
            String name = g.name();
            String stage = g.stages().contains(dev.pointsman.gateway.guardrail.Stage.INPUT) ? "input" : "output";
            Map<String, Object> globalParams = ruleParams(name);
            FacetView global = new FacetView(g.enabled(), modeStr(g.mode()), globalParams);

            var override = guardrailTenant.forRule(orgId, name);
            FacetView tenant = override == null ? null
                    : new FacetView(override.enabled(), modeStr(override.mode()), override.params());

            FacetView effective = new FacetView(
                    guardrailResolver.effectiveEnabled(g, g.enabled(), orgId),
                    modeStr(guardrailResolver.effectiveMode(g, g.mode(), orgId)),
                    effectiveParams(name, globalParams, orgId));
            out.add(new TenantRuleView(name, stage, g.order(),
                    guardrailSettings.tenantPolicyFor(name), global, tenant, effective,
                    globalParams.get("patterns_source") == null ? null : "gateway-config"));
        }
        return out;
    }

    private static String modeStr(dev.pointsman.gateway.guardrail.GuardrailMode m) {
        return m.name().toLowerCase(java.util.Locale.ROOT);
    }

    // ── the WORKSPACE (three-level) guardrail projection ──────────────────────────

    /** WHICH LEVEL IS IN FORCE, per facet: "global" | "organization" | "team". Computed from
     *  PREFIX FOLDS of the resolver's own path-walking functions - the value at (global), at
     *  (global+tenant), at (global+tenant+group) - and named as the level where the value last
     *  changed. Operator-agnostic by construction: no operator is re-implemented here, so a
     *  changed fold changes this answer automatically, and a level whose row exists but does
     *  not move the value (an enforce over an enforce) is correctly NOT the binding one. */
    public record BindingView(String enabled, String mode, Map<String, String> params) { }

    public record GroupRuleView(String rule, String stage, int order, String tenant_policy,
                                FacetView global, FacetView tenant, FacetView group,
                                FacetView effective, BindingView binding,
                                @JsonProperty("patterns_source") String patternsSource) { }

    /** For one workspace: each rule's global floor, the org's row, the group's row (either may
     *  be null - absent rows inherit), the THREE-LEVEL effective, and the binding level per
     *  facet - all through the same resolver the eval loop uses (one source of truth). */
    public List<GroupRuleView> workspaceGuardrails(java.util.UUID orgId, java.util.UUID workspaceId) {
        dev.pointsman.gateway.core.scope.ScopePath orgPath =
                dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(null, orgId).path();
        dev.pointsman.gateway.core.scope.ScopePath groupPath =
                dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(workspaceId, orgId).path();
        String org = orgId.toString();
        var groupRows = guardrailTenant.allForScope(
                dev.pointsman.gateway.core.store.Derivation.appScopeId(workspaceId));
        List<dev.pointsman.gateway.guardrail.Guardrail> ordered = guardrailBeans.stream()
                .sorted(java.util.Comparator
                        .comparing((dev.pointsman.gateway.guardrail.Guardrail g) ->
                                g.stages().contains(dev.pointsman.gateway.guardrail.Stage.INPUT) ? 0 : 1)
                        .thenComparingInt(dev.pointsman.gateway.guardrail.Guardrail::order))
                .toList();
        List<GroupRuleView> out = new ArrayList<>();
        for (dev.pointsman.gateway.guardrail.Guardrail g : ordered) {
            String name = g.name();
            String stage = g.stages().contains(dev.pointsman.gateway.guardrail.Stage.INPUT) ? "input" : "output";
            Map<String, Object> globalParams = ruleParams(name);
            FacetView global = new FacetView(g.enabled(), modeStr(g.mode()), globalParams);
            var tOv = guardrailTenant.forRule(org, name);
            FacetView tenant = tOv == null ? null
                    : new FacetView(tOv.enabled(), modeStr(tOv.mode()), tOv.params());
            var gOv = groupRows.get(name);
            FacetView group = gOv == null ? null
                    : new FacetView(gOv.enabled(), modeStr(gOv.mode()), gOv.params());

            // the three prefix folds - the resolver's own operators, never a refold here
            boolean e0 = g.enabled();
            boolean e1 = guardrailResolver.effectiveEnabledAt(g, e0, orgPath);
            boolean e2 = guardrailResolver.effectiveEnabledAt(g, e0, groupPath);
            dev.pointsman.gateway.guardrail.GuardrailMode m0 = g.mode();
            dev.pointsman.gateway.guardrail.GuardrailMode m1 = guardrailResolver.effectiveModeAt(g, m0, orgPath);
            dev.pointsman.gateway.guardrail.GuardrailMode m2 = guardrailResolver.effectiveModeAt(g, m0, groupPath);
            Map<String, Object> p1 = effectiveParamsAt(name, globalParams, orgPath);
            Map<String, Object> p2 = effectiveParamsAt(name, globalParams, groupPath);

            Map<String, String> paramBinding = new LinkedHashMap<>();
            for (String key : globalParams.keySet()) {
                paramBinding.put(key, level(
                        !java.util.Objects.equals(p2.get(key), p1.get(key)),
                        !java.util.Objects.equals(p1.get(key), globalParams.get(key))));
            }
            out.add(new GroupRuleView(name, stage, g.order(),
                    guardrailSettings.tenantPolicyFor(name),
                    global, tenant, group,
                    new FacetView(e2, modeStr(m2), p2),
                    new BindingView(level(e2 != e1, e1 != e0), level(m2 != m1, m1 != m0), paramBinding),
                    globalParams.get("patterns_source") == null ? null : "gateway-config"));
        }
        return out;
    }

    private static String level(boolean teamChanged, boolean orgChanged) {
        return teamChanged ? "team" : orgChanged ? "organization" : "global";
    }

    /** The path-walking twin of {@link #effectiveParams}: the same declared-clamp walk, folded
     *  by the resolver's {@code ...At} functions. Both adapters read the same descriptors, so
     *  they cannot disagree about WHICH params compose. */
    private Map<String, Object> effectiveParamsAt(String name, Map<String, Object> globalParams,
                                                  dev.pointsman.gateway.core.scope.ScopePath path) {
        Map<String, Object> eff = new LinkedHashMap<>(globalParams);
        for (dev.pointsman.gateway.guardrail.ParamDescriptor d : descriptorsFor(name)) {
            Object globalValue = globalParams.get(d.name());
            switch (d.clamp()) {
                case MIN -> {
                    if (globalValue instanceof Number n) {
                        eff.put(d.name(), guardrailResolver.effectiveIntParamAt(name, d.name(),
                                n.intValue(), path, d.unsetValue()));
                    }
                }
                default -> { }   // MAX/NONE/UNRULED: the global value stands, as in the tenant view
            }
        }
        return eff;
    }

    /**
     * The clamped params for the tenant view, driven by EACH RULE'S DECLARED CLAMP rather than by
     * a switch over rule names. The switch was a frozen map keyed by rule name - exactly what
     * ParamDescriptor exists to prevent - and it had already drifted: the three count rules were
     * absent from it, so this surface showed their GLOBAL max while the engine applied a clamped
     * one. Two screens, two answers.
     *
     * <p>Now the projection and the resolver read the same two declarations, the clamp and the
     * unset marker, so they cannot disagree. A rule the projection has never heard of appears
     * correctly the day it lands, with no edit here.
     */
    private Map<String, Object> effectiveParams(String name, Map<String, Object> globalParams, String orgId) {
        Map<String, Object> eff = new LinkedHashMap<>(globalParams);
        for (dev.pointsman.gateway.guardrail.ParamDescriptor d : descriptorsFor(name)) {
            Object globalValue = globalParams.get(d.name());
            switch (d.clamp()) {
                case MIN -> {
                    if (globalValue instanceof Number n) {
                        eff.put(d.name(), guardrailResolver.effectiveIntParam(name, d.name(),
                                n.intValue(), orgId, d.unsetValue()));
                    }
                }
                // MAX/NONE have no tenant clamp; UNRULED is deliberately not composed (no ruled
                // direction), so both leave the global value standing - the honest rendering.
                default -> { }
            }
        }
        return eff;
    }

    /** A rule's declared param descriptors, by rule name; empty when the rule declares none. */
    private List<dev.pointsman.gateway.guardrail.ParamDescriptor> descriptorsFor(String name) {
        return guardrailBeans.stream()
                .filter(g -> g.name().equals(name))
                .findFirst()
                .map(dev.pointsman.gateway.guardrail.Guardrail::paramDescriptors)
                .orElse(List.of());
    }

    // ── provenance ─────────────────────────────────────────────────────────────

    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.pipeline.RequestAdmission> admissionProvider;
    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.routing.bandit.DirectRequestLearning> directLearningProvider;

    @org.springframework.beans.factory.annotation.Autowired
    void setResolutionSources(
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.pipeline.RequestAdmission> admission,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.routing.bandit.DirectRequestLearning> direct) {
        this.admissionProvider = admission;
        this.directLearningProvider = direct;
    }

    private Entry entry(String key, Object value, String mutability, String description) {
        return new Entry(key, value, sourceOf(key), mutability, description);
    }

    /** The best-effort property-source walk (see class javadoc for the honest limits). */
    private String sourceOf(String key) {
        if (!(env instanceof ConfigurableEnvironment configurable)) {
            return "default";
        }
        for (PropertySource<?> source : configurable.getPropertySources()) {
            String name = source.getName() == null ? "" : source.getName();
            // Boot's aggregating view ("configurationProperties") sits FIRST and answers for
            // every key that exists ANYWHERE — walking through it misclassifies all yaml as
            // an override (found live in P5a). Skip aggregators; classify concrete sources.
            if ("configurationProperties".equals(name)) {
                continue;
            }
            boolean present = source.containsProperty(key);
            // Constructor-bound properties use Boot's relaxed environment spelling (hyphens
            // removed). Use the same adapter per concrete source without trusting the aggregator.
            if (!present) {
                var propertyName = org.springframework.boot.context.properties.source.ConfigurationPropertyName.of(key);
                for (var boundSource : org.springframework.boot.context.properties.source.ConfigurationPropertySources.from(source)) {
                    if (boundSource.getConfigurationProperty(propertyName) != null) {
                        present = true;
                        break;
                    }
                }
            }
            if (!present) continue;
            if (name.contains("applicationConfig") || name.contains("Config resource")
                    || name.contains("application.yml") || name.contains("application.properties")) {
                return "yaml";
            }
            return "env-override";   // manager (actuator writes), system env/props, test overrides
        }
        return "default";
    }
}
