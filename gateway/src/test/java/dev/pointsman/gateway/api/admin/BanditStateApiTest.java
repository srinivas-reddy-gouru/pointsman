package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.routing.bandit.BanditParameters;
import dev.pointsman.gateway.routing.bandit.BanditParametersRegistry;
import dev.pointsman.gateway.routing.bandit.LinTSSampling;
import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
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
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P6b — {@code GET /admin/bandit/state}, the belief-state read. No table to seed: the registry IS the
 * data source, so each case swaps a {@link BanditParameters} snapshot in through the registry's own
 * public test seam ({@code swap()} — "exactly as a successful poll would"), or leaves it null.
 * H2 fast path is fine here: nothing touches SQL.
 *
 * <ul>
 *   <li><b>M-CROSS-ORG-ISOLATION</b> — a TENANT_ADMIN/VIEWER sees only sampling keys prefixed with
 *       their own org + ':'; a client {@code ?org=} at a foreign org is ignored; the ':' is part of
 *       the prefix so a look-alike org id cannot bleed through. Mutation: honor the client org for a
 *       non-ADMIN, or drop the prefix filter → red.</li>
 *   <li><b>M-LEARNING-NOT-FETCHED</b> — a null registry serializes {@code fetched: false} with no
 *       workloads and no fabricated posteriors; it stays DISTINCT from a live registry that simply
 *       has no workloads for this org. Mutation: coalesce null to an empty-belief payload → red.</li>
 *   <li><b>M-LINTS-DISCLOSED</b> — LinTS sampling keys are COUNTED into {@code lints_key_count}
 *       (scoped identically) and never appear among the Beta workloads. Mutation: drop the count → red.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"pointsman.test.context-fork=bandit-state", "pointsman.bandit.enabled=true"})
@ActiveProfiles("test")
class BanditStateApiTest {

    @LocalServerPort int port;

    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired BanditParametersRegistry registry;

    private final UUID orgA = UUID.randomUUID();
    private final UUID orgB = UUID.randomUUID();

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        accounts.save(new AdminAccount("tenantA", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgA));
        accounts.save(new AdminAccount("viewerA", passwordEncoder.encode("pw"), Role.VIEWER, orgA));
        registry.swap(snapshot());
    }

    /** Two orgs' Beta workloads + a LinTS key per org (never Beta-rendered, only counted). */
    private BanditParameters snapshot() {
        Map<String, Map<String, Beta>> keys = Map.of(
                orgA + ":code", Map.of("claude-sonnet-4-6", new Beta(31, 8), "gpt-4o", new Beta(7, 13)),
                orgA + ":chat", Map.of("claude-opus-4-8", new Beta(20, 9)),
                orgB + ":code", Map.of("claude-haiku-4-5", new Beta(12, 4)));
        LinTSSampling.Arm arm = new LinTSSampling.Arm(new double[]{0.1, 0.2}, new double[][]{{1, 0}, {0, 1}});
        Map<String, Map<String, LinTSSampling.Arm>> lints = Map.of(
                orgA + ":extract", Map.of("gpt-4o", arm),
                orgB + ":summarize", Map.of("gpt-4o", arm));
        // orgA:code's leader carries an R7 offline prior worth 10 pseudo-observations; every
        // other arm is pure traffic. The surface has to be able to tell them apart.
        Map<String, Map<String, Double>> seeded = Map.of(
                orgA + ":code", Map.of("claude-sonnet-4-6", 10.0));
        return new BanditParameters(412L, keys, System.currentTimeMillis(), lints, seeded);
    }

    @Test
    @SuppressWarnings("unchecked")
    void workloadAndArmPagesAreBoundedScopedAndDeterministic() {
        var keys = new java.util.HashMap<String,Map<String,Beta>>();
        var arms = new java.util.HashMap<String,Beta>();
        for (int i=0;i<61;i++) arms.put("arm-"+String.format("%03d",i),new Beta(2,2));
        for (int i=0;i<61;i++) keys.put(orgA+":task-"+String.format("%03d",i),Map.copyOf(arms));
        keys.put(orgB+":foreign",Map.of("secret",new Beta(3,1)));
        registry.swap(new BanditParameters(55L,keys,System.currentTimeMillis(),Map.of()));
        var first=get("viewerA","/admin/bandit/state/page?size=25&org="+orgB).getBody();
        assertThat(((Number)first.get("total")).intValue()).isEqualTo(61);
        assertThat((List<?>)first.get("workloads")).hasSize(25);
        assertThat(first.toString()).doesNotContain("secret");
        assertThat((List<Map>)first.get("workloads")).allSatisfy(w -> assertThat((List<?>)w.get("arms")).isEmpty());
        var detail=get("tenantA","/admin/bandit/state/arms?sampling_key="+orgA+":task-000&page=2&size=25").getBody();
        assertThat((List<?>)detail.get("items")).hasSize(11);
        assertThat(((List<Map>)detail.get("items")).getFirst().get("arm")).isEqualTo("arm-050");
        assertThat(get("tenantA","/admin/bandit/state/arms?sampling_key="+orgB+":foreign").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("viewerA","/admin/bandit/state/page?size=101").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((List<?>)get("tenantA","/admin/bandit/state/page?search=_%").getBody().get("workloads")).isEmpty();
        registry.swap(null);
        assertThat(get("viewerA","/admin/bandit/state/page").getBody()).containsEntry("fetched",false);
    }

    // ── the cost sampler's state (16 Oct 2026) ─────────────────────────────────────

    @Autowired dev.pointsman.gateway.quality.routing.QualityCostSelector costSampler;

    @org.junit.jupiter.api.Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-COST-STATE-ISOLATION: the cost-state read shows a tenant only its own groups and profiles; "
            + "a profile serving every org and other tenants' state reach an ADMIN only")
    void costStateIsTenantScoped() {
        String globalProfile = "-|global-" + orgA;
        costSampler.failedObservedIn(dev.pointsman.gateway.routing.bandit.CostObjectiveScope.scopeOf(orgA.toString(), "cheap"), dev.pointsman.gateway.routing.strategy.RouteCandidate.of("v", "m-a"));
        costSampler.failedObservedIn(dev.pointsman.gateway.quality.routing.QualityCostSelector.key(orgA, "prof-a"), dev.pointsman.gateway.routing.strategy.RouteCandidate.of("v", "m-a"));
        costSampler.failedObservedIn(dev.pointsman.gateway.routing.bandit.CostObjectiveScope.scopeOf(orgB.toString(), "cheap"), dev.pointsman.gateway.routing.strategy.RouteCandidate.of("v", "m-b"));
        costSampler.failedObservedIn(globalProfile, dev.pointsman.gateway.routing.strategy.RouteCandidate.of("v", "m-g"));

        Map<String, Object> mine = get("tenantA", "/admin/bandit/cost-state?org=" + orgB).getBody();
        List<Map<String, Object>> scopes = (List<Map<String, Object>>) mine.get("scopes");
        assertThat(scopes).extracting(s -> s.get("kind") + ":" + s.get("name"))
                .as("own group + own profile; a foreign ?org= is ignored")
                .containsExactlyInAnyOrder("group:cheap", "profile:prof-a");
        assertThat(scopes).allSatisfy(s -> assertThat(s.get("tenant")).isEqualTo(orgA.toString()));
        assertThat(mine.get("total_items")).isEqualTo(2);
        assertThat(mine.get("learn_from_direct")).isEqualTo("off");
        Map<String, Object> member = ((List<Map<String, Object>>) scopes.get(0).get("members")).get(0);
        assertThat(((Number) member.get("observations")).doubleValue()).as("a failure adds no cost observation").isZero();
        assertThat(((Number) member.get("cost_vs_declared")).doubleValue()).as("no observation: as declared").isEqualTo(1.0);
        assertThat(((Number) member.get("completed")).doubleValue()).isLessThan(0.9);
        assertThat(member.get("provider")).as("an arm is a deployment: provider and model (F2)").isEqualTo("v");
        assertThat(member.get("model")).isEqualTo("m-a");
        assertThat(member).as("not priced yet: the read says so rather than guessing").containsEntry("price", null);
        // F3 (closure batch, 18 Oct 2026): the applied updates, cumulative, bound to the sampler that counted them
        assertThat(((Number) member.get("failure_updates")).longValue()).as("the failure was applied").isEqualTo(1L);
        assertThat(((Number) member.get("priced_updates")).longValue()).isZero();
        assertThat(((Number) member.get("reliability_updates")).longValue()).isZero();
        assertThat(mine.get("sampler_instance")).as("the counts name their sampler").isEqualTo(costSampler.instance());

        Map<String, Object> all = get("admin", "/admin/bandit/cost-state?size=100").getBody();
        assertThat((List<Map<String, Object>>) all.get("scopes")).extracting(s -> String.valueOf(s.get("name")))
                .contains("prof-a", "global-" + orgA);
        assertThat((List<Map<String, Object>>) all.get("scopes"))
                .anySatisfy(s -> assertThat(s).containsEntry("name", "global-" + orgA).containsEntry("tenant", null));
    }

    // ── M-SEED-DISCLOSED ───────────────────────────────────────────────────────────

    @org.junit.jupiter.api.Test
    @DisplayName("M-SEED-DISCLOSED: a warm-started arm's belief is decomposed into offline prior "
            + "and live traffic - an unseeded arm reads zero, never blank")
    void aWarmStartedArmDeclaresHowMuchOfItsBeliefIsOffline() {
        var body = get("admin", "/admin/bandit/state?org=" + orgA).getBody();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> workloads = (List<Map<String, Object>>) body.get("workloads");
        Map<String, Object> code = workloads.stream()
                .filter(w -> (orgA + ":code").equals(w.get("sampling_key")))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> arms = (List<Map<String, Object>>) code.get("arms");

        Map<String, Object> seededArm = arms.stream()
                .filter(a -> "claude-sonnet-4-6".equals(a.get("arm"))).findFirst().orElseThrow();
        Map<String, Object> liveOnly = arms.stream()
                .filter(a -> "gpt-4o".equals(a.get("arm"))).findFirst().orElseThrow();

        // Beta(31,8): 37 observations of evidence, of which 10 came from a bake-off.
        assertThat(((Number) seededArm.get("seeded_observations")).doubleValue()).isEqualTo(10.0);
        assertThat(((Number) seededArm.get("live_observations")).doubleValue()).isEqualTo(27.0);
        // Beta(7,13): 18 observations, all of them traffic. Zero, present, never absent - the
        // same "an unseeded arm SAYS it is unseeded" posture as the three fetched states above.
        assertThat(((Number) liveOnly.get("seeded_observations")).doubleValue()).isEqualTo(0.0);
        assertThat(((Number) liveOnly.get("live_observations")).doubleValue()).isEqualTo(18.0);
    }

    // ── M-CROSS-ORG-ISOLATION ──────────────────────────────────────────────────────

    @Test
    @DisplayName("M-CROSS-ORG-ISOLATION: a tenant sees only their own org's workloads — a foreign ?org= is ignored")
    void tenantSeesOnlyOwnOrgWorkloads() {
        List<String> own = samplingKeys(get("tenantA", "/admin/bandit/state"));
        assertThat(own).containsExactlyInAnyOrder(orgA + ":code", orgA + ":chat");
        assertThat(own).noneMatch(k -> k.startsWith(orgB.toString()));

        List<String> spoofed = samplingKeys(get("tenantA", "/admin/bandit/state?org=" + orgB));
        assertThat(spoofed).as("client-supplied foreign org must be ignored")
                .containsExactlyInAnyOrder(orgA + ":code", orgA + ":chat");
    }

    @Test
    @DisplayName("VIEWER is org-scoped too; an ADMIN reads every tenant and narrows with ?org=")
    void viewerScopedAdminCrossTenant() {
        assertThat(samplingKeys(get("viewerA", "/admin/bandit/state")))
                .containsExactlyInAnyOrder(orgA + ":code", orgA + ":chat");

        assertThat(samplingKeys(get("admin", "/admin/bandit/state")))
                .contains(orgA + ":code", orgA + ":chat", orgB + ":code");

        assertThat(samplingKeys(get("admin", "/admin/bandit/state?org=" + orgB)))
                .containsExactly(orgB + ":code");
    }

    @Test
    @DisplayName("the ':' is part of the prefix — a look-alike org id cannot bleed into another's view")
    void prefixIncludesTheDelimiter() {
        // "<orgA>X:code" shares orgA's id as a STRING prefix but is a different tenant. Without the
        // ':' in the predicate it would leak into orgA's view.
        Map<String, Map<String, Beta>> keys = Map.of(
                orgA + ":code", Map.of("claude-sonnet-4-6", new Beta(31, 8)),
                orgA + "X:code", Map.of("gpt-4o", new Beta(5, 5)));
        registry.swap(new BanditParameters(9L, keys, System.currentTimeMillis(), Map.of()));

        assertThat(samplingKeys(get("tenantA", "/admin/bandit/state")))
                .containsExactly(orgA + ":code");
    }

    // ── M-LEARNING-NOT-FETCHED ──────────────────────────────────────────────────────

    @Test
    @DisplayName("M-LEARNING-NOT-FETCHED: a null registry is 'not fetched', never fabricated belief")
    void nullRegistryIsNotFetched() {
        registry.swap(null);
        Map<String, Object> body = get("tenantA", "/admin/bandit/state").getBody();

        assertThat(body.get("enabled")).as("the learner IS on — only the fetch hasn't landed").isEqualTo(true);
        assertThat(body.get("fetched")).isEqualTo(false);
        assertThat((List<?>) body.get("workloads")).isEmpty();
        assertThat(body.get("version")).as("no version is invented for a registry never polled").isNull();
        assertThat(body.get("fetched_at")).isNull();
        assertThat(body.get("age_seconds")).isNull();
    }

    @Test
    @DisplayName("the two empty states stay DISTINCT: never-fetched vs. live-but-no-workloads-for-this-org")
    void twoEmptyStatesAreDistinct() {
        // live registry, but this org has no bandit workloads at all
        UUID orgC = UUID.randomUUID();
        accounts.save(new AdminAccount("tenantC", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgC));
        Map<String, Object> live = get("tenantC", "/admin/bandit/state").getBody();
        assertThat(live.get("enabled")).isEqualTo(true);
        assertThat(live.get("fetched")).as("the registry IS populated — just not for this org").isEqualTo(true);
        assertThat((List<?>) live.get("workloads")).isEmpty();
        assertThat(live.get("version")).isNotNull();

        registry.swap(null);
        Map<String, Object> never = get("tenantC", "/admin/bandit/state").getBody();
        assertThat(never.get("enabled")).isEqualTo(true);
        assertThat(never.get("fetched")).isEqualTo(false);
        assertThat(never.get("version")).isNull();
    }

    // ── M-LINTS-DISCLOSED ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("M-LINTS-DISCLOSED: LinTS keys are counted (org-scoped) and never rendered as Beta workloads")
    void lintsKeysAreCountedNotDrawn() {
        Map<String, Object> tenant = get("tenantA", "/admin/bandit/state").getBody();
        assertThat(((Number) tenant.get("lints_key_count")).longValue())
                .as("orgA's single LinTS key, scoped like the workloads").isEqualTo(1);
        assertThat(samplingKeys(tenant)).noneMatch(k -> k.endsWith(":extract"));   // never a Beta card

        Map<String, Object> operator = get("admin", "/admin/bandit/state").getBody();
        assertThat(((Number) operator.get("lints_key_count")).longValue()).isEqualTo(2);
    }

    // ── the belief payload itself ───────────────────────────────────────────────────

    @Test
    @DisplayName("arms carry alpha/beta + the posterior mean, ranked best-first; liveness travels with them")
    @SuppressWarnings("unchecked")
    void armsCarryBeliefAndLiveness() {
        Map<String, Object> body = get("tenantA", "/admin/bandit/state").getBody();
        assertThat(((Number) body.get("version")).longValue()).isEqualTo(412L);
        assertThat(body.get("age_seconds")).isNotNull();
        assertThat(((Number) body.get("poll_interval_ms")).longValue()).isEqualTo(10000L);

        Map<String, Object> code = workloads(body).stream()
                .filter(w -> (orgA + ":code").equals(w.get("sampling_key"))).findFirst().orElseThrow();
        assertThat(code.get("task_type")).isEqualTo("code");
        assertThat(code.get("tenant")).isEqualTo(orgA.toString());

        List<Map<String, Object>> arms = (List<Map<String, Object>>) code.get("arms");
        assertThat(arms).hasSize(2);
        assertThat(arms.get(0).get("arm")).as("ranked by posterior mean, best first").isEqualTo("claude-sonnet-4-6");
        assertThat(((Number) arms.get(0).get("alpha")).doubleValue()).isEqualTo(31.0);
        assertThat(((Number) arms.get(0).get("mean")).doubleValue()).isCloseTo(31.0 / 39.0, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    @DisplayName("the endpoint requires authentication")
    void requiresAuth() {
        ResponseEntity<Map<String, Object>> r = rest.exchange(url("/admin/bandit/state"), HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() { });
        assertThat(r.getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private ResponseEntity<Map<String, Object>> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").exchange(url(path), HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> workloads(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("workloads");
    }

    private static List<String> samplingKeys(Map<String, Object> body) {
        return workloads(body).stream().map(w -> (String) w.get("sampling_key")).toList();
    }

    private static List<String> samplingKeys(ResponseEntity<Map<String, Object>> r) {
        return samplingKeys(r.getBody());
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
