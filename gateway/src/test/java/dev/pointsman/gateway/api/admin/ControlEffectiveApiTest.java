package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P5a — the honest read surface. The load-bearing pins:
 * <ul>
 *   <li><b>M-STALE-EFFECTIVE</b>: the endpoint must report the CURRENT Environment value for
 *       live entries (this context overrides the cache threshold to 0.95) — serving the bound
 *       yaml/record default (0.92) instead reddens the effective-values-are-effective test.</li>
 *   <li><b>M-CONTROL-OPEN</b>: widen the gate → the viewer-403 test reddens.</li>
 *   <li>the secret/namespace pin: every key is {@code pointsman.*} (spring.* excluded wholesale),
 *       nothing credential-adjacent rides along (the export secret-grep pattern).</li>
 *   <li><b>M-NO-INVALIDATE</b> (org limits): the after-commit key-hash fan-out is what makes a
 *       limit change bite immediately — dropping it leaves the resolver serving the STALE bundle
 *       for a full cache TTL → the immediate-bite assertion reddens.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=control-effective")
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class ControlEffectiveApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired
    dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;
    @Autowired IdentityResolver resolver;
    @Autowired org.springframework.core.env.ConfigurableEnvironment environment;
    @Autowired dev.pointsman.gateway.tenancy.AdminAuditEventRepository audits;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        users.save(new AdminAccount("viewer", passwordEncoder.encode("pw"), Role.VIEWER));
    }

    @Test
    @DisplayName("ADMIN-only (M-CONTROL-OPEN's target): a VIEWER gets 403")
    void adminOnly() {
        var res = rest.withBasicAuth("viewer", "pw").getForEntity(url("/admin/control/effective"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var ok = rest.withBasicAuth("admin", "pw").getForEntity(url("/admin/control/effective"), Map.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("effective values ARE effective (M-STALE-EFFECTIVE's target): a RUNTIME Environment write shows, the bound default can't")
    void effectiveValuesAreEffective() {
        // simulate the operator's actuator flow: a runtime write into the writable "manager"
        // source — AFTER binding, so CacheProperties still holds the startup default (0.92).
        // Serving the bound record's value instead of the live Environment read is the lie.
        var sources = environment.getPropertySources();
        sources.addFirst(new org.springframework.core.env.MapPropertySource("manager",
                Map.of("pointsman.cache.modalities.text.threshold", "0.95")));
        try {
            Map<String, Object> body = get("/admin/control/effective");
            List<Map<String, Object>> cache = (List<Map<String, Object>>) body.get("cache");
            Map<String, Object> threshold = cache.stream()
                    .filter(e -> "pointsman.cache.modalities.text.threshold".equals(e.get("key")))
                    .findFirst().orElseThrow();
            assertThat(((Number) threshold.get("value")).doubleValue()).isEqualTo(0.95);
            assertThat(threshold.get("mutability")).isEqualTo("live");
            assertThat(threshold.get("source")).isEqualTo("env-override");
        } finally {
            sources.remove("manager");   // never leak the override into the sibling tests
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("16 Oct 2026: the resolution settings and learn-from-direct are reported from the beans that apply "
            + "them, and a bandit group reports its objective (null for any other strategy)")
    void resolutionLearnFromDirectAndGroupObjective() {
        Map<String, Object> body = get("/admin/control/effective");
        List<Map<String, Object>> routing = (List<Map<String, Object>>) body.get("routing");
        Map<String, Object> byKey = new java.util.HashMap<>();
        routing.forEach(e -> byKey.put((String) e.get("key"), e.get("value")));
        assertThat(byKey).containsEntry("pointsman.resolution.omitted-model", "route")
                .containsEntry("pointsman.resolution.on-denied", "reject")
                .containsEntry("pointsman.bandit.learn-from-direct", "off");
        List<Map<String, Object>> groups = routing.stream()
                .filter(e -> ((String) e.get("key")).startsWith("pointsman.routing.groups."))
                .map(e -> (Map<String, Object>) e.get("value")).toList();
        assertThat(groups).as("routing.yml ships at least one bandit group")
                .anySatisfy(g -> assertThat(g).containsEntry("strategy", "bandit").containsEntry("objective", "balanced"));
        assertThat(groups).allSatisfy(g -> {
            if (!"bandit".equals(g.get("strategy"))) {
                assertThat(g.get("objective")).as("objective is a bandit property").isNull();
            }
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the capacity threshold is REPORTED as a value, from the registry that applies it")
    void capacityThresholdIsReportedNotDescribed() {
        Map<String, Object> body = get("/admin/control/effective");
        List<Map<String, Object>> routing = (List<Map<String, Object>>) body.get("routing");
        Map<String, Object> e = routing.stream()
                .filter(x -> "pointsman.routing.capacity-threshold".equals(x.get("key"))).findFirst().orElseThrow();
        assertThat(((Number) e.get("value")).doubleValue()).isEqualTo(0.90);
        assertThat(e.get("mutability")).isEqualTo("boot");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the four blocks arrive with provenance + mutability on every entry")
    void fourBlocksWithTags() {
        Map<String, Object> body = get("/admin/control/effective");
        for (String domain : List.of("routing", "guardrails", "budgets", "cache")) {
            List<Map<String, Object>> entries = (List<Map<String, Object>>) body.get(domain);
            assertThat(entries).as(domain).isNotEmpty();
            for (Map<String, Object> e : entries) {
                assertThat((String) e.get("key")).startsWith("pointsman.");
                if (java.util.Set.of("pointsman.ratelimit.global-rpm", "pointsman.ratelimit.global-tpm",
                        "pointsman.ratelimit.global-budget-micros").contains(e.get("key"))) {
                    assertThat(e).containsEntry("source", "runtime-holder").containsEntry("mutability", "boot");
                } else {
                    assertThat(e.get("source")).isIn("yaml", "default", "env-override");
                }
                assertThat(e.get("mutability")).isIn("boot", "refreshable", "live");
                assertThat((String) e.get("description")).isNotBlank();
            }
        }
        // source classification is REAL, not membership theater (the live-found aggregator bug):
        // a yaml-set key reports yaml; the untouched live threshold reports default
        List<Map<String, Object>> cacheEntries = (List<Map<String, Object>>) body.get("cache");
        Map<String, Object> enabled = cacheEntries.stream()
                .filter(e -> "pointsman.cache.enabled".equals(e.get("key"))).findFirst().orElseThrow();
        assertThat(enabled.get("source")).as("pointsman.cache.enabled is set in application.yml").isEqualTo("yaml");
        Map<String, Object> th = cacheEntries.stream()
                .filter(e -> "pointsman.cache.modalities.text.threshold".equals(e.get("key"))).findFirst().orElseThrow();
        assertThat(th.get("source")).as("the threshold is yaml-set (0.92) until an operator writes the manager source")
                .isEqualTo("yaml");

        // the Phase-0 vocabulary, present: budgets carry refreshable (the rebindable bean),
        // guardrails are all boot (constructor-compiled rules)
        List<Map<String, Object>> budgets = (List<Map<String, Object>>) body.get("budgets");
        assertThat(budgets.stream().anyMatch(e -> "refreshable".equals(e.get("mutability")))).isTrue();
        for (String suffix : List.of("global-rpm", "global-tpm", "global-budget-micros", "global-concurrency")) {
            Map<String, Object> ceiling = budgets.stream()
                    .filter(e -> ("pointsman.ratelimit." + suffix).equals(e.get("key")))
                    .findFirst().orElseThrow();
            assertThat((String) ceiling.get("description"))
                    .contains("Gateway-wide", "shared across organizations", "null means uncapped")
                    .doesNotContain("tenant-wide", "organization-wide");
        }
        List<Map<String, Object>> guardrails = (List<Map<String, Object>>) body.get("guardrails");
        assertThat(guardrails).hasSize(29);   // chain 3 + 8 v0.1 + 6 Pack-1 + 5 Pack-2 + 2 Pack-3 + 2 GR-4 + 3 GR-6
                                              // (was 9 v0.1: allowed-models retired into the identity allow-set, V29)
        // P5b: chain-level entries stay boot; the 9 rule entries flip to live (DB-editable)
        assertThat(guardrails.stream()
                .filter(e -> !((String) e.get("key")).contains(".rules."))
                .allMatch(e -> "boot".equals(e.get("mutability")))).isTrue();
        assertThat(guardrails.stream()
                .filter(e -> ((String) e.get("key")).contains(".rules."))
                .allMatch(e -> "live".equals(e.get("mutability")))).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("strategy availability names the switched-off rules, and a disabled Jev projects no versions, key or endpoint")
    void strategyAvailabilityAndDisabledJevProjection() {
        Map<String, Object> body = get("/admin/control/effective");
        List<Map<String, Object>> routing = (List<Map<String, Object>>) body.get("routing");
        Map<String, Object> availability = (Map<String, Object>) routing.stream()
                .filter(x -> "pointsman.routing.strategy-availability".equals(x.get("key"))).findFirst().orElseThrow().get("value");
        assertThat(availability.keySet()).containsExactlyInAnyOrderElementsOf(
                dev.pointsman.gateway.routing.strategy.RoutingStrategies.canonicalNames());
        assertThat(availability.get("priority")).isEqualTo("registered");
        assertThat(availability.get("jev")).as("the test profile does not enable Jev").isEqualTo("unregistered");
        Map<String, Object> enabled = routing.stream()
                .filter(x -> "pointsman.jev.enabled".equals(x.get("key"))).findFirst().orElseThrow();
        assertThat(enabled.get("value")).isEqualTo(false);
        assertThat(enabled.get("mutability")).isEqualTo("boot");
        // off = nothing else: no versions to read, and never a credential or endpoint under any state
        assertThat(routing.stream().map(x -> (String) x.get("key"))
                .filter(k -> k.startsWith("pointsman.jev.")).toList()).containsExactly("pointsman.jev.enabled");
        assertThat(routing.stream().map(x -> (String) x.get("key")))
                .noneMatch(k -> k.contains("api-key") || k.contains("apiKey") || k.contains("endpoint") || k.contains("allowed-tenants"));
    }

    @Autowired List<dev.pointsman.gateway.guardrail.Guardrail> guardrailBeans;

    @Autowired org.springframework.context.ApplicationContext context;

    /**
     * M-RECORD-REFRESHABLE: a key bound by a constructor-bound record can never truthfully carry
     * the {@code refreshable} badge.
     *
     * <p>The mechanism, and why this is a structural fact rather than a judgement. Spring Cloud
     * refreshes configuration two ways, and only two: it rebinds a mutable properties class
     * IN PLACE, so every consumer holding the reference sees the new values; or it recreates a
     * {@code @RefreshScope} bean behind a CGLIB proxy, so every call reaches the new instance.
     * A record is final and immutable, so neither applies - refresh constructs a fresh instance
     * and every constructor-injected consumer keeps the old one. Nineteen of this codebase's
     * twenty-nine properties types are records. {@code CacheThresholds} works around it by
     * reading the Environment on every call, which is the third shape and is badged {@code live}.
     *
     * <p>So the badge would be a lie, and the specific harm is that the operator gets a 200 from
     * {@code POST /actuator/refresh} and no signal at all: a refresh that silently no-ops is
     * worse than one that refuses. Every entry currently badged {@code refreshable} is legitimate,
     * so this pin is green the day it is written. That is the point - it is what stops someone
     * badging a record {@code refreshable} in six months because it read as right.
     *
     * <p>Keys with no properties type behind them are skipped, not assumed innocent: they are
     * {@code @Value} injections, and the only legal refreshable shape for those is a
     * {@code @RefreshScope} bean, which this cannot see from the wire.
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-RECORD-REFRESHABLE: nothing bound by a record may claim `refreshable`")
    void recordBoundKeysAreNeverBadgedRefreshable() {
        Map<String, Class<?>> boundTypes = new java.util.HashMap<>();
        for (Object bean : context.getBeansWithAnnotation(
                org.springframework.boot.context.properties.ConfigurationProperties.class).values()) {
            Class<?> type = org.springframework.util.ClassUtils.getUserClass(bean);
            var ann = org.springframework.core.annotation.AnnotationUtils.findAnnotation(
                    type, org.springframework.boot.context.properties.ConfigurationProperties.class);
            if (ann != null && !ann.prefix().isBlank()) {
                boundTypes.put(ann.prefix(), type);
            }
        }
        assertThat(boundTypes).as("the context binds @ConfigurationProperties types").isNotEmpty();

        Map<String, Object> body = get("/admin/control/effective");
        int checked = 0;
        for (String domain : List.of("routing", "guardrails", "budgets", "cache")) {
            for (Map<String, Object> e : (List<Map<String, Object>>) body.get(domain)) {
                if (!"refreshable".equals(e.get("mutability"))) {
                    continue;
                }
                Class<?> owner = bindingTypeFor((String) e.get("key"), boundTypes);
                if (owner == null) {
                    continue;   // a @Value key; its holder's refresh shape is not visible here
                }
                checked++;
                assertThat(owner.isRecord()).as(
                        e.get("key") + " is bound by " + owner.getSimpleName() + ", a record. "
                        + "Spring Cloud cannot rebind a constructor-bound record in place nor "
                        + "CGLIB-proxy it, so an operator's refresh returns 200 and changes "
                        + "nothing. Badge it boot, or move the read to the Environment and badge "
                        + "it live").isFalse();
            }
        }
        assertThat(checked)
                .as("the pin must actually examine record-checkable refreshable keys, not pass vacuously")
                .isPositive();
    }

    /** The properties type that binds {@code key}, or null when no bound type owns it. Matches the
     *  longest declared prefix, then requires the next path segment to be a real component of that
     *  type - a prefix match alone would wrongly claim every @Value key under pointsman.routing. */
    private static Class<?> bindingTypeFor(String key, Map<String, Class<?>> boundTypes) {
        String best = null;
        for (String prefix : boundTypes.keySet()) {
            if (key.startsWith(prefix + ".") && (best == null || prefix.length() > best.length())) {
                best = prefix;
            }
        }
        if (best == null) {
            return null;
        }
        Class<?> type = boundTypes.get(best);
        String head = camel(key.substring(best.length() + 1).split("\\.")[0]);
        if (type.isRecord()) {
            return java.util.Arrays.stream(type.getRecordComponents())
                    .anyMatch(c -> c.getName().equals(head)) ? type : null;
        }
        String get = "get" + Character.toUpperCase(head.charAt(0)) + head.substring(1);
        String is = "is" + Character.toUpperCase(head.charAt(0)) + head.substring(1);
        return java.util.Arrays.stream(type.getMethods())
                .anyMatch(m -> m.getParameterCount() == 0
                        && (m.getName().equals(get) || m.getName().equals(is))) ? type : null;
    }

    /** Spring's relaxed binding, narrowed to the one form these keys use: kebab-case to camelCase. */
    private static String camel(String kebab) {
        StringBuilder out = new StringBuilder();
        boolean up = false;
        for (char c : kebab.toCharArray()) {
            if (c == '-') {
                up = true;
            } else {
                out.append(up ? Character.toUpperCase(c) : c);
                up = false;
            }
        }
        return out.toString();
    }

    /**
     * UX-1: the HONEST stages projection — a both-stage rule's entry carries both values in the
     * additive {@code stages} list, while the legacy single {@code stage} stays untouched (it
     * collapses both-stage rules to "input" — the audit's lying-diagram finding — and dies with
     * the page it feeds in UX-2, not before).
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("UX-1: a both-stage rule carries both values in `stages`; legacy `stage` unchanged")
    void bothStageRuleCarriesBothStages() {
        Map<String, Object> body = get("/admin/control/effective");
        List<Map<String, Object>> entries = (List<Map<String, Object>>) body.get("guardrails");
        Map<String, Object> moderation = entries.stream()
                .filter(e -> "pointsman.guardrails.rules.openai-moderation".equals(e.get("key")))
                .findFirst().orElseThrow();
        Map<String, Object> v = (Map<String, Object>) moderation.get("value");
        assertThat((List<String>) v.get("stages")).containsExactly("input", "output");
        assertThat(v.get("stage")).as("the legacy field is frozen until UX-2 removes its consumer")
                .isEqualTo("input");

        Map<String, Object> inputOnly = entries.stream()
                .filter(e -> "pointsman.guardrails.rules.max-messages".equals(e.get("key")))
                .findFirst().orElseThrow();
        assertThat((List<String>) ((Map<String, Object>) inputOnly.get("value")).get("stages"))
                .containsExactly("input");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("THE SEQUENCE PIN (M-CHAIN-ORDER's target): the endpoint's rule order IS the bean chain's order — asserted against the beans, never a literal list")
    void guardrailSequenceEqualsTheChains() {
        // the truth: the same sort GuardrailService.sortedFor walks — INPUT then OUTPUT, order() asc
        List<String> chainSequence = guardrailBeans.stream()
                .sorted(java.util.Comparator
                        .comparing((dev.pointsman.gateway.guardrail.Guardrail g) ->
                                g.stages().contains(dev.pointsman.gateway.guardrail.Stage.INPUT) ? 0 : 1)
                        .thenComparingInt(dev.pointsman.gateway.guardrail.Guardrail::order))
                .map(dev.pointsman.gateway.guardrail.Guardrail::name)
                .toList();

        Map<String, Object> body = get("/admin/control/effective");
        List<Map<String, Object>> entries = (List<Map<String, Object>>) body.get("guardrails");
        List<String> endpointSequence = entries.stream()
                .filter(e -> ((String) e.get("key")).contains(".rules."))
                .map(e -> ((String) e.get("key")).replace("pointsman.guardrails.rules.", ""))
                .toList();
        assertThat(endpointSequence).as("a diagram in the wrong order is a lying diagram")
                .containsExactlyElementsOf(chainSequence);

        // and every rule entry carries the flow's data: stage + order, straight from the bean
        for (Map<String, Object> e : entries) {
            if (!((String) e.get("key")).contains(".rules.")) continue;
            Map<String, Object> v = (Map<String, Object>) e.get("value");
            assertThat(v.get("stage")).isIn("input", "output");
            assertThat(v.get("order")).isInstanceOf(Number.class);
        }
    }

    @Test
    @DisplayName("the namespace/secret pin: pointsman.* only, nothing credential-adjacent (the export grep pattern)")
    void secretAndNamespaceClean() {
        String raw = rest.withBasicAuth("admin", "pw").getForEntity(url("/admin/control/effective"), String.class).getBody();
        assertThat(raw).doesNotContain("spring.");
        assertThat(raw).doesNotContainIgnoringCase("password");
        assertThat(raw).doesNotContainIgnoringCase("credential");
        assertThat(raw).doesNotContain("sk-");
        String pathValue = System.getenv("PATH");
        assertThat(pathValue).isNotBlank();
        assertThat(raw).as("no env VALUE rides along").doesNotContain(pathValue);
        // the routing groups arrive as the explicit snake_case DTO, never the raw record
        assertThat(raw).doesNotContain("downgradeTo");
        assertThat(raw).doesNotContain("learnedWeights");
    }

    // ── the org-limits editor's backend ────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("org limits: the four-metric replace round-trips, audits, and BITES IMMEDIATELY (M-NO-INVALIDATE's target)")
    void orgLimitsRoundTripAndImmediateBite() {
        // create an org + a key, and warm the identity cache with the OLD limits
        Map<String, Object> created = rest.withBasicAuth("admin", "pw").postForEntity(
                url("/admin/organizations"), Map.of("name", "Limits Co"), Map.class).getBody();
        UUID orgId = UUID.fromString((String) created.get("id"));
        Map<String, Object> issued = rest.withBasicAuth("admin", "pw").postForEntity(
                url("/admin/organizations/" + orgId + "/keys"), Map.of("label", "bite", "kind", "service"), Map.class).getBody();
        String rawKey = (String) issued.get("key");
        assertThat(resolver.resolve(rawKey)).isPresent();   // cached now, org limits all null

        Map<String, Object> updated = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/organizations/" + orgId + "/limits"),
                HttpMethod.PUT,
                new HttpEntity<>(Map.of(
                        "rpm_limit", 42, "tpm_limit", 9000, "max_budget", 12.5,
                        "concurrency_limit", 3)),   // V21: budget_window is rejected, not accepted
                Map.class).getBody();
        assertThat(((Number) updated.get("rpm_limit")).intValue()).isEqualTo(42);

        // the widened GET carries all five (Slice 1a: the roster is now the paginated page envelope)
        Map<String, Object> rosterBody = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/organizations?size=100"), Map.class).getBody();
        List<Map<String, Object>> orgs = (List<Map<String, Object>>) rosterBody.get("items");
        Map<String, Object> mine = orgs.stream()
                .filter(o -> orgId.toString().equals(o.get("id"))).findFirst().orElseThrow();
        assertThat(((Number) mine.get("tpm_limit")).intValue()).isEqualTo(9000);
        assertThat(((Number) mine.get("concurrency_limit")).intValue()).isEqualTo(3);

        // IMMEDIATE BITE: the after-commit fan-out evicted the cached bundle — the next resolve
        // sees the new org limits NOW, not after a cache TTL (the quiet-lie failure mode)
        assertThat(limitRules.findById(dev.pointsman.gateway.core.store.Derivation
                        .limitRuleId("org", "rpm", orgId))
                .orElseThrow().toDomain().budget().intValue())
                .as("limit changes must bite immediately - the rule row IS the limit now")
                .isEqualTo(42);

        // and the write audits (the ruling's second rider)
        assertThat(audits.findAll().stream()
                .anyMatch(a -> "org.update_limits".equals(a.getAction()))).isTrue();
    }

    @Test
    @DisplayName("org limits PUT is ADMIN-only, like the rest of the org surface")
    void orgLimitsAdminOnly() {
        Map<String, Object> created = rest.withBasicAuth("admin", "pw").postForEntity(
                url("/admin/organizations"), Map.of("name", "Gate Co"), Map.class).getBody();
        var res = rest.withBasicAuth("viewer", "pw").exchange(
                url("/admin/organizations/" + created.get("id") + "/limits"),
                HttpMethod.PUT,
                new HttpEntity<>(Map.of("rpm_limit", 1)),
                Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private String url(String p) {
        return "http://localhost:" + port + p;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> get(String path) {
        var res = rest.withBasicAuth("admin", "pw").getForEntity(url(path), Map.class);
        assertThat(res.getStatusCode()).as("GET %s → %s", path, res.getBody()).isEqualTo(HttpStatus.OK);
        return res.getBody();
    }
}
