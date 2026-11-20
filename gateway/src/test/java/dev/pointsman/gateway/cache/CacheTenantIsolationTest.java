package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.Organization;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.exactly;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE headline invariant #2: one org's cached answer is NEVER served to another org. This is
 * genuinely a CACHE test, so it opts into the cache explicitly ({@link WithSemanticCache}) —
 * the test profile defaults cache-off so everything else exercises the real request path.
 * (Extracted from ApiKeyAuthIntegrationTest in the cache-off slice.)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.auth.require-virtual-key=true",
        // campaign 73: an ORDINARY (non-quality, cache-eligible) group whose members are registry rows; the group key
        // is no model alias, so its cache identity must come from its members (GenerationBindingThroughTheController)
        "pointsman.routing.groups.gen-group.strategy=priority",
        "pointsman.routing.groups.gen-group.candidates[0].provider=gen-row",
        "pointsman.routing.groups.gen-group.candidates[0].model=gen-a",
        "pointsman.routing.groups.gen-group.candidates[1].provider=gen-row",
        "pointsman.routing.groups.gen-group.candidates[1].model=gen-b",
        // campaign 75: a second ordinary group whose members both fail, so the ladder leaves the group for a member's
        // registry fallback (Review 74 F1, the group/tier path)
        "pointsman.routing.groups.gen-group2.strategy=priority",
        "pointsman.routing.groups.gen-group2.candidates[0].provider=row-c",
        "pointsman.routing.groups.gen-group2.candidates[0].model=gen-c1",
        "pointsman.routing.groups.gen-group2.candidates[1].provider=row-c",
        "pointsman.routing.groups.gen-group2.candidates[1].model=gen-c2"})
@ActiveProfiles("test")
@WithSemanticCache
class CacheTenantIsolationTest {

    // Successor of gb3: production sends nothing again after a provider's error answer (RepeatPolicy.EVIDENCE_ONLY, pinned
    // in AmbiguousSendRuleTest and the rewritten contract tests). This class uses error answers to make the ladder hop and
    // examines what a hop does, so it installs the permissive test policy and restores production after every test.
    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.routing.ModelRouter repeatPolicyRouter;

    @org.junit.jupiter.api.BeforeEach
    void permitRepeatsForLadderMechanics() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProductionRepeatPolicy() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);
    }

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    private static final String ANSWER = """
            {
              "id": "c", "object": "chat.completion", "created": 1700000000, "model": "gpt-4o-mini",
              "choices": [{"index": 0, "message": {"role": "assistant", "content": "ok"}, "finish_reason": "stop"}],
              "usage": {"prompt_tokens": 5, "completion_tokens": 1, "total_tokens": 6}
            }
            """;

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired dev.pointsman.gateway.registry.admin.RegistryProviderRepository providerRepo;
    @Autowired dev.pointsman.gateway.registry.admin.RegistryModelRepository modelRepo;
    @Autowired dev.pointsman.gateway.registry.ModelRegistry modelRegistry;
    @Autowired io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry breakerRegistry;
    @Autowired SingleFlight singleFlight;
    @Autowired dev.pointsman.gateway.tenancy.UsageEventRepository usageEvents;
    @Autowired dev.pointsman.gateway.routing.DeploymentRegistry deployments;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    private String rawA;
    private String rawB;

    @BeforeEach
    void seed() {
        provider.resetAll();
        provider.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json").withBody(ANSWER)));
        rawA = issueKey("Cache Org A " + System.nanoTime());
        rawB = issueKey("Cache Org B " + System.nanoTime());
    }

    private String issueKey(String orgName) {
        Organization org = admin.createOrganization(orgName, IdentityAdminService.LimitSpec.NONE);
        return admin.issueKey(new KeySpec(orgName, null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null)).rawKey();
    }

    private ResponseEntity<Map> chat(String rawKey, String prompt) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        Map<String, Object> body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", prompt)),
                "stream", false);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), Map.class);
    }

    @Test
    void cacheIsIsolatedBetweenOrgs() {
        String prompt = "what is the capital city of France please " + System.nanoTime();

        // Org A: first call is a MISS → provider call #1, then cached for A.
        ResponseEntity<Map> a1 = chat(rawA, prompt);
        assertThat(a1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(a1.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");

        // Org B, same prompt: must NOT see A's cached answer → MISS → provider call #2.
        ResponseEntity<Map> b1 = chat(rawB, prompt);
        assertThat(b1.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");

        // Org A again: served from A's cache → HIT, no new provider call.
        ResponseEntity<Map> a2 = chat(rawA, prompt);
        assertThat(a2.getHeaders().getFirst("X-Cache")).startsWith("HIT");

        // Exactly two provider calls total proves B never hit A's cache.
        provider.verify(exactly(2), postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    /**
     * Campaign 73, Review 72 F1, through the REAL controller, cache, router, registry and row-backed adapter against a
     * loopback upstream that echoes the setting it received ("effort=<value> model=<id>"). The rule under test: every
     * answer a client receives - fresh, exact replay, semantic replay or shared flight - was generated under the
     * configuration the request was admitted under. Barriers are latches inside the upstream, never sleeps.
     */
    @org.junit.jupiter.api.Nested
    class GenerationBindingThroughTheController {

        private com.sun.net.httpserver.HttpServer upstream;
        private final java.util.List<com.fasterxml.jackson.databind.JsonNode> bodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final java.util.Set<String> failing = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private volatile java.util.concurrent.CountDownLatch arrived = new java.util.concurrent.CountDownLatch(1);
        private volatile java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(0);
        private final java.util.concurrent.atomic.AtomicBoolean holdNext = new java.util.concurrent.atomic.AtomicBoolean();
        /** campaign 75: hold only the next request FOR this model (a fallback's), null = the next request of any model */
        private final java.util.concurrent.atomic.AtomicReference<String> holdModel = new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> arrivals = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        private final com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        private String key;

        @BeforeEach
        void rows() throws java.io.IOException {
            upstream = com.sun.net.httpserver.HttpServer.create(
                    new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
            upstream.createContext("/", this::handle);
            // one handler thread per exchange: a held exchange must not stop a concurrent one from arriving
            upstream.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
            upstream.start();
            // breakers are context-wide state: a deliberate 500 in one case must not exclude a provider in the next
            breakerRegistry.getAllCircuitBreakers().forEach(io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            dev.pointsman.gateway.registry.admin.RegistryProvider row = providerRepo.findByName("gen-row")
                    .orElseGet(() -> new dev.pointsman.gateway.registry.admin.RegistryProvider("gen-row", "openai_compatible"));
            row.setBaseUrl(base);
            row.setCredentialRef("env:HOME");
            row = providerRepo.save(row);
            dev.pointsman.gateway.registry.admin.RegistryProvider row2 = providerRepo.findByName("gen-row2")
                    .orElseGet(() -> new dev.pointsman.gateway.registry.admin.RegistryProvider("gen-row2", "openai_compatible"));
            row2.setBaseUrl(base);
            row2.setCredentialRef("env:HOME");
            row2 = providerRepo.save(row2);
            dev.pointsman.gateway.registry.admin.RegistryProvider row3 = providerRepo.findByName("gen-row3")
                    .orElseGet(() -> new dev.pointsman.gateway.registry.admin.RegistryProvider("gen-row3", "openai_compatible"));
            row3.setBaseUrl(base);
            row3.setCredentialRef("env:HOME");
            row3 = providerRepo.save(row3);
            java.util.Map<String, java.util.UUID> own = new java.util.HashMap<>();
            for (String name : List.of("row-p", "row-p2", "row-p3", "row-p4", "row-c")) {   // one row per failing primary
                dev.pointsman.gateway.registry.admin.RegistryProvider r = providerRepo.findByName(name)
                        .orElseGet(() -> new dev.pointsman.gateway.registry.admin.RegistryProvider(name, "openai_compatible"));
                r.setBaseUrl(base);
                r.setCredentialRef("env:HOME");
                own.put(name, providerRepo.save(r).getId());
            }
            dev.pointsman.gateway.registry.admin.RegistryProvider openai = providerRepo.findByName("openai")
                    .orElseGet(() -> providerRepo.save(new dev.pointsman.gateway.registry.admin.RegistryProvider("openai", "openai")));
            modelRepo.deleteAll();
            // the enclosing class's model, so its isolation test keeps a registry row whatever the order
            save(openai.getId(), "gpt-4o-mini", null, null);
            save(row.getId(), "gen-a", null, null);
            save(row.getId(), "gen-b", "low", null);
            save(row.getId(), "gen-z", null, null);
            save(row.getId(), "gen-d", "low", null);
            save(row.getId(), "gen-s", "low", null);
            save(row3.getId(), "gen-f", "low", "gen-g");   // its own row: its deliberate 500s touch no other case
            save(row2.getId(), "gen-g", "high", null);
            // campaign 75 (Review 74): primaries that fall back to a model OUTSIDE their route
            save(own.get("row-p"), "gen-p", null, "gen-q");       // A: undeclared primary -> undeclared fallback
            save(row2.getId(), "gen-q", null, null);
            save(own.get("row-p2"), "gen-p2", "low", "gen-q2");   // B: low primary -> low fallback
            save(row2.getId(), "gen-q2", "low", null);
            save(own.get("row-p3"), "gen-p3", "low", "gen-q3");   // guard: low primary -> high fallback, no change
            save(row2.getId(), "gen-q3", "high", null);
            save(own.get("row-p4"), "gen-p4", null, "gen-q4");    // compatible sharing positive control
            save(row2.getId(), "gen-q4", null, null);
            save(own.get("row-c"), "gen-c1", null, "gen-q5");     // the group's member fallback
            save(own.get("row-c"), "gen-c2", null, null);
            save(row2.getId(), "gen-q5", null, null);
            save(row.getId(), "gen-u", null, null);                // unrelated to every route under test
            modelRegistry.reload();
            key = issueKey("Gen Org " + System.nanoTime());
        }

        @org.junit.jupiter.api.AfterEach
        void stop() {
            release.countDown();
            pool.shutdownNow();
            upstream.stop(0);
        }

        // 1 - a direct call; the registry reloads while the provider response is pending

        @Test
        void aResponseCompletingAfterAReloadIsPublishedUnderTheConfigurationThatGeneratedIt() throws Exception {
            String prompt = "which river flows through the old town of the capital " + System.nanoTime() + "?";
            hold();
            java.util.concurrent.Future<ResponseEntity<Map>> pending = pool.submit(() -> post("gen-d", prompt));
            assertThat(arrived.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            setEffort("gen-d", "high");                       // the reload lands while the provider is working
            release.countDown();
            ResponseEntity<Map> first = pending.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(content(first)).isEqualTo("effort=low model=gen-d");   // dispatched before the reload

            ResponseEntity<Map> exactAfter = post("gen-d", prompt);
            assertThat(content(exactAfter)).as("exact reuse after the reload carries the CURRENT setting")
                    .isEqualTo("effort=high model=gen-d");
            assertThat(exactAfter.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
            ResponseEntity<Map> semanticAfter = post("gen-d", prompt.substring(0, prompt.length() - 1));
            assertThat(content(semanticAfter)).as("semantic reuse after the reload carries the CURRENT setting")
                    .isEqualTo("effort=high model=gen-d");
            ResponseEntity<Map> again = post("gen-d", prompt);
            assertThat(again.getHeaders().getFirst("X-Cache")).as("the current setting's answer is reused").startsWith("HIT");
            assertThat(content(again)).isEqualTo("effort=high model=gen-d");

            setEffort("gen-d", "low");                        // back to the in-flight answer's configuration
            ResponseEntity<Map> back = post("gen-d", prompt);
            assertThat(back.getHeaders().getFirst("X-Cache")).as("the in-flight answer was published under LOW")
                    .startsWith("HIT");
            assertThat(content(back)).isEqualTo("effort=low model=gen-d");
        }

        // 2 - an ordinary group with no matching model alias; a member's setting changes

        @Test
        void aGroupMembersSettingIsPartOfTheGroupsIdentityAndAnUnrelatedModelIsNot() {
            String prompt = "name the largest planet please " + System.nanoTime();
            ResponseEntity<Map> first = post("gen-group", prompt);
            assertThat(content(first)).isEqualTo("effort=none model=gen-a");
            assertThat(first.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
            ResponseEntity<Map> second = post("gen-group", prompt);
            assertThat(content(second)).isEqualTo("effort=none model=gen-a");
            assertThat(second.getHeaders().getFirst("X-Cache")).startsWith("HIT");

            setPrice("gen-z", "0.0009");                      // campaign 75: a NON-generation change anywhere keeps the
            assertThat(post("gen-group", prompt).getHeaders().getFirst("X-Cache"))   // group's answers valid (any GENERATION
                    .as("negative control: an unrelated price change does not invalidate the group").startsWith("HIT");   // change does)

            setEffort("gen-b", "high");                       // a member that did not serve
            ResponseEntity<Map> afterMember = post("gen-group", prompt);
            assertThat(afterMember.getHeaders().getFirst("X-Cache")).as("a member's change changes the group key").isEqualTo("MISS");

            setEffort("gen-a", "medium");                     // the serving member
            ResponseEntity<Map> afterServing = post("gen-group", prompt);
            assertThat(afterServing.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
            assertThat(content(afterServing)).isEqualTo("effort=medium model=gen-a");
        }

        // 3 - single-flight never shares across configurations

        @Test
        void aRequestAdmittedUnderANewConfigurationNeverJoinsAFlightOfTheOldOne() throws Exception {
            String prompt = "how many legs does a spider have " + System.nanoTime();
            hold();
            java.util.concurrent.Future<ResponseEntity<Map>> leader = pool.submit(() -> post("gen-s", prompt));
            assertThat(arrived.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            setEffort("gen-s", "high");
            java.util.concurrent.CountDownLatch second = new java.util.concurrent.CountDownLatch(1);
            arrived = second;                                 // the next arrival at the upstream counts here
            java.util.concurrent.Future<ResponseEntity<Map>> follower = pool.submit(() -> post("gen-s", prompt));
            assertThat(second.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    .as("the request under the new configuration reached the upstream itself (it did not wait on the old flight)")
                    .isTrue();
            release.countDown();
            assertThat(content(leader.get(15, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo("effort=low model=gen-s");
            assertThat(content(follower.get(15, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo("effort=high model=gen-s");
        }

        @Test
        void identicalRequestsUnderOneConfigurationStillShareOneFlight() throws Exception {
            String prompt = "what colour is the clear sky at noon " + System.nanoTime();
            hold();
            java.util.concurrent.Future<ResponseEntity<Map>> leader = pool.submit(() -> post("gen-s", prompt));
            assertThat(arrived.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            java.util.concurrent.Future<ResponseEntity<Map>> follower = pool.submit(() -> post("gen-s", prompt));
            // deterministic barrier on STATE, not time: release the leader only once the follower has joined its flight
            // (campaign 73 estate 1 showed a follower can otherwise miss the lookup and arrive after the flight closed)
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(() -> singleFlight.followersWaiting() == 1);
            release.countDown();
            assertThat(content(leader.get(15, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo("effort=low model=gen-s");
            assertThat(content(follower.get(15, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo("effort=low model=gen-s");
            assertThat(bodies.stream().filter(b -> b.path("messages").toString().contains("clear sky")).count())
                    .as("positive control: coalescing still works within one configuration").isEqualTo(1);
        }

        // 4 - fallback to a different model and configuration

        @Test
        void aFallbackAnswerIsNotPublishedUnderTheRequestedModelsIdentity() {
            String prompt = "spell the word cat backwards " + System.nanoTime();
            failing.add("gen-f");
            ResponseEntity<Map> viaFallback = post("gen-f", prompt);
            assertThat(content(viaFallback)).isEqualTo("effort=high model=gen-g");
            failing.clear();
            breakerRegistry.getAllCircuitBreakers().forEach(io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
            ResponseEntity<Map> direct = post("gen-f", prompt);
            assertThat(content(direct)).as("the fallback's high answer was not published as the requested model's low answer")
                    .isEqualTo("effort=low model=gen-f");
            assertThat(direct.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
            // provenance: the setting each serving attempt actually ran with
            assertThat(viaFallback.getHeaders().getFirst("X-Served-Generation")).isEqualTo("reasoning_effort=high");
            assertThat(direct.getHeaders().getFirst("X-Served-Generation")).isEqualTo("reasoning_effort=low");
        }

        // ── campaign 75: Review 74 F1 residual (fallback-only configuration changes) ──────────────────────

        /** A: an undeclared fallback's cached answer must not survive the fallback gaining a setting - exact and
         *  semantic - and absent -> low -> high -> absent returns to the original configuration's entry. */
        @Test
        void aCachedFallbackAnswerDoesNotSurviveTheFallbacksSettingChange() {
            String prompt = "list three primary colours for a painter please " + System.nanoTime() + "?";
            String para = prompt.substring(0, prompt.length() - 1);
            failing.add("gen-p");
            assertThat(content(post("gen-p", prompt))).isEqualTo("effort=none model=gen-q");   // fallback, cached under P
            failing.clear();
            breakerRegistry.getAllCircuitBreakers().forEach(io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
            ResponseEntity<Map> same = post("gen-p", prompt);
            assertThat(same.getHeaders().getFirst("X-Cache")).as("positive control: unchanged configuration reuses")
                    .startsWith("HIT");
            assertThat(content(same)).isEqualTo("effort=none model=gen-q");

            setEffort("gen-q", "low");                                         // ONLY the fallback changes
            ResponseEntity<Map> exact = post("gen-p", prompt);
            assertThat(content(exact)).as("exact replay of the old fallback answer is gone").isEqualTo("effort=none model=gen-p");
            assertThat(exact.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
            assertThat(content(post("gen-p", para))).as("semantic replay of the old fallback answer is gone")
                    .isEqualTo("effort=none model=gen-p");

            setEffort("gen-q", "high");
            ResponseEntity<Map> high = post("gen-p", prompt);
            assertThat(high.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
            assertThat(content(high)).isEqualTo("effort=none model=gen-p");

            clearEffort("gen-q");                                              // absent again: the original configuration
            ResponseEntity<Map> back = post("gen-p", prompt);
            assertThat(back.getHeaders().getFirst("X-Cache")).as("the original configuration's entry is valid again")
                    .startsWith("HIT");
            assertThat(content(back)).isEqualTo("effort=none model=gen-q");
        }

        /** A, the group/tier path: both members fail, a member's registry fallback serves; only that fallback changes. */
        @Test
        void aGroupsFallbackAnswerDoesNotSurviveTheFallbacksSettingChange() {
            String prompt = "what is the boiling point of water at sea level " + System.nanoTime();
            failing.addAll(List.of("gen-c1", "gen-c2"));
            assertThat(content(post("gen-group2", prompt))).isEqualTo("effort=none model=gen-q5");
            failing.clear();
            breakerRegistry.getAllCircuitBreakers().forEach(io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
            assertThat(post("gen-group2", prompt).getHeaders().getFirst("X-Cache")).as("positive control").startsWith("HIT");
            setEffort("gen-q5", "low");
            ResponseEntity<Map> after = post("gen-group2", prompt);
            assertThat(after.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
            assertThat(content(after)).isEqualTo("effort=none model=gen-c1");
        }

        /** The documented trade-off: ANY generation change invalidates every route; a non-generation change (a price)
         *  on any row does not. */
        @Test
        void aGenerationChangeAnywhereInvalidatesAndANonGenerationChangeDoesNot() {
            String prompt = "name a mammal that can fly " + System.nanoTime();
            assertThat(content(post("gen-a", prompt))).isEqualTo("effort=none model=gen-a");
            setPrice("gen-u", "0.0009");
            assertThat(post("gen-a", prompt).getHeaders().getFirst("X-Cache"))
                    .as("negative control: a price change is not a generation change").startsWith("HIT");
            setEffort("gen-u", "low");
            assertThat(post("gen-a", prompt).getHeaders().getFirst("X-Cache"))
                    .as("any model's generation change invalidates cached work across routes").isEqualTo("MISS");
            setEffort("gen-u", "none");
            assertThat(post("gen-a", prompt).getHeaders().getFirst("X-Cache"))
                    .as("explicit none is a different configuration from low and from absent").isEqualTo("MISS");
        }

        /** B: a fallback answer held in flight; only the fallback's setting changes; a new request must not share it. */
        @Test
        void aRequestAdmittedAfterAFallbacksChangeNeverSharesTheOldFallbacksFlight() throws Exception {
            String prompt = "how many days are in a leap year " + System.nanoTime();
            failing.add("gen-p2");
            hold("gen-q2");
            java.util.concurrent.Future<ResponseEntity<Map>> leader = pool.submit(() -> post("gen-p2", prompt, "c75-lead-" + prompt.hashCode()));
            assertThat(arrived.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            setEffort("gen-q2", "high");                                       // ONLY the fallback changes
            int before = arrivalsFor("gen-q2");
            java.util.concurrent.Future<ResponseEntity<Map>> follower = pool.submit(() -> post("gen-p2", prompt, "c75-follow-" + prompt.hashCode()));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10))
                    .until(() -> arrivalsFor("gen-q2") == before + 1);         // it dispatched itself, while the leader is held
            release.countDown();
            assertThat(content(leader.get(15, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo("effort=low model=gen-q2");
            ResponseEntity<Map> f = follower.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(content(f)).as("the follower's own bound attempt, at the new setting").isEqualTo("effort=high model=gen-q2");
            assertThat(f.getHeaders().getFirst("X-Served-Generation")).isEqualTo("reasoning_effort=high");
            var lr = row("c75-lead-" + prompt.hashCode());
            var fr = row("c75-follow-" + prompt.hashCode());
            assertThat(fr.getOrigin()).as("the follower paid its own attempt").isEqualTo("UPSTREAM");
            assertThat(fr.getCostUsd()).isPositive();
            assertThat(lr.getOrigin()).isEqualTo("UPSTREAM");
            assertThat(deployments.inFlight("gen-row2:gen-q2")).as("every attempt's slot released").isZero();
            assertThat(deployments.inFlight("row-p2:gen-p2")).isZero();
        }

        @Test
        void aFallbackThinkingChangeInvalidatesItsPreviouslyCachedAnswer() {
            String prompt = "name three colors for a mural " + System.nanoTime();
            failing.add("gen-p");
            ResponseEntity<Map> old = post("gen-p", prompt);
            assertThat(content(old)).isEqualTo("effort=none model=gen-q");
            failing.clear();
            breakerRegistry.getAllCircuitBreakers().forEach(io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
            assertThat(post("gen-p", prompt).getHeaders().getFirst("X-Cache")).startsWith("HIT");

            setThinking("gen-q", "disabled"); // only the fallback's generation configuration changes
            ResponseEntity<Map> fresh = post("gen-p", prompt);
            assertThat(fresh.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
            assertThat(content(fresh)).isEqualTo("effort=none model=gen-p");
        }

        @Test
        void aFallbackThinkingChangeSeparatesNewRequestsFromAnOldInFlightAnswer() throws Exception {
            String prompt = "name the days in a leap year " + System.nanoTime();
            failing.add("gen-p2");
            hold("gen-q2");
            java.util.concurrent.Future<ResponseEntity<Map>> leader =
                    pool.submit(() -> post("gen-p2", prompt, "kimi-lead-" + prompt.hashCode()));
            assertThat(arrived.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            setThinking("gen-q2", "disabled");
            int before = arrivalsFor("gen-q2");
            java.util.concurrent.Future<ResponseEntity<Map>> follower =
                    pool.submit(() -> post("gen-p2", prompt, "kimi-follow-" + prompt.hashCode()));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10))
                    .until(() -> arrivalsFor("gen-q2") == before + 1);
            release.countDown();
            assertThat(content(leader.get(15, java.util.concurrent.TimeUnit.SECONDS)))
                    .isEqualTo("effort=low model=gen-q2");
            ResponseEntity<Map> result = follower.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(content(result)).isEqualTo("effort=none model=gen-q2");
            assertThat(result.getHeaders().getFirst("X-Served-Generation"))
                    .isEqualTo("thinking_mode=disabled");
            assertThat(row("kimi-follow-" + prompt.hashCode()).getOrigin()).isEqualTo("UPSTREAM");
        }

        /** The sharing guard (same configuration): the leader served a fallback OUTSIDE the follower's route whose
         *  setting is declared; the follower rejects the shared result BEFORE delivery and executes itself. */
        @Test
        void aFollowerRejectsASharedResultItsScopeCannotEstablishAndPaysItsOwnAttempt() throws Exception {
            String prompt = "spell the word dog in capitals " + System.nanoTime();
            failing.add("gen-p3");
            double refusedBefore = refused();
            hold("gen-q3");
            java.util.concurrent.Future<ResponseEntity<Map>> leader = pool.submit(() -> post("gen-p3", prompt, "c75-glead-" + prompt.hashCode()));
            assertThat(arrived.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            java.util.concurrent.Future<ResponseEntity<Map>> follower = pool.submit(() -> post("gen-p3", prompt, "c75-gfollow-" + prompt.hashCode()));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(() -> singleFlight.followersWaiting() == 1);
            release.countDown();
            assertThat(content(leader.get(15, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo("effort=high model=gen-q3");
            ResponseEntity<Map> f = follower.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(content(f)).isEqualTo("effort=high model=gen-q3");
            assertThat(arrivalsFor("gen-q3")).as("the follower executed independently: a second send").isEqualTo(2);
            assertThat(row("c75-gfollow-" + prompt.hashCode()).getOrigin()).as("not a coalesced delivery").isEqualTo("UPSTREAM");
            assertThat(row("c75-gfollow-" + prompt.hashCode()).getCostUsd()).isPositive();
            assertThat(refused() - refusedBefore).isEqualTo(1.0);
            assertThat(deployments.inFlight("gen-row2:gen-q3")).isZero();
        }

        /** Positive control: a compatible fallback flight (nothing declared on the route or the fallback) is shared. */
        @Test
        void aCompatibleFallbackFlightIsStillShared() throws Exception {
            String prompt = "what colour is a ripe banana " + System.nanoTime();
            failing.add("gen-p4");
            hold("gen-q4");
            java.util.concurrent.Future<ResponseEntity<Map>> leader = pool.submit(() -> post("gen-p4", prompt, "c75-clead-" + prompt.hashCode()));
            assertThat(arrived.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            java.util.concurrent.Future<ResponseEntity<Map>> follower = pool.submit(() -> post("gen-p4", prompt, "c75-cfollow-" + prompt.hashCode()));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(() -> singleFlight.followersWaiting() == 1);
            release.countDown();
            assertThat(content(leader.get(15, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo("effort=none model=gen-q4");
            assertThat(content(follower.get(15, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo("effort=none model=gen-q4");
            assertThat(arrivalsFor("gen-q4")).as("one send, shared").isEqualTo(1);
            assertThat(row("c75-cfollow-" + prompt.hashCode()).getOrigin()).isEqualTo("COALESCED");
        }

        private double refused() {
            var c = meters.find("gateway.cache.share_refused").tag("reason", "generation_unbound").counter();
            return c == null ? 0.0 : c.count();
        }

        // fixtures

        private void hold() {
            hold(null);
        }

        private void hold(String model) {
            arrived = new java.util.concurrent.CountDownLatch(1);
            release = new java.util.concurrent.CountDownLatch(1);
            holdModel.set(model);
            holdNext.set(true);
        }

        private int arrivalsFor(String model) {
            return arrivals.getOrDefault(model, new java.util.concurrent.atomic.AtomicInteger()).get();
        }

        /** Remove the setting entirely (absent), not "none". */
        private void clearEffort(String id) {
            dev.pointsman.gateway.registry.admin.RegistryModel m = modelRepo.findAll().stream()
                    .filter(r -> id.equals(r.getModelId())).findFirst().orElseThrow();
            java.util.Map<String, Object> caps = new java.util.HashMap<>(m.getCapabilities() == null ? Map.of() : m.getCapabilities());
            caps.remove("reasoning_effort");
            m.setCapabilities(caps);
            modelRepo.save(m);
            modelRegistry.reload();
        }

        private void setPrice(String id, String out) {
            dev.pointsman.gateway.registry.admin.RegistryModel m = modelRepo.findAll().stream()
                    .filter(r -> id.equals(r.getModelId())).findFirst().orElseThrow();
            m.setOutputPer1k(new java.math.BigDecimal(out));
            modelRepo.save(m);
            modelRegistry.reload();
        }

        @SuppressWarnings("rawtypes")
        private ResponseEntity<Map> post(String model, String prompt, String requestId) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(key);
            headers.set("X-Request-ID", requestId);
            Map<String, Object> body = Map.of("model", model, "temperature", 0, "max_tokens", 64,
                    "messages", List.of(Map.of("role", "user", "content", prompt)), "stream", false);
            return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                    new HttpEntity<>(body, headers), Map.class);
        }

        /** The ledger row of one client request (the recorder is asynchronous). */
        private dev.pointsman.gateway.tenancy.UsageEvent row(String requestId) {
            return org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(
                    () -> usageEvents.findAll().stream().filter(e -> requestId.equals(e.getClientRequestId())).findFirst(),
                    java.util.Optional::isPresent).orElseThrow();
        }

        private void save(java.util.UUID provider, String id, String effort, String fallback) {
            dev.pointsman.gateway.registry.admin.RegistryModel m = new dev.pointsman.gateway.registry.admin.RegistryModel(provider, id);
            m.setEnabled(true);
            m.setInputPer1k(new java.math.BigDecimal("0.0001"));
            m.setOutputPer1k(new java.math.BigDecimal("0.0002"));
            m.setContextWindow(128_000);
            java.util.Map<String, Object> caps = new java.util.HashMap<>();
            if (effort != null) {
                caps.put("reasoning_effort", effort);
            }
            m.setCapabilities(caps);
            m.setFallbackModel(fallback);
            modelRepo.save(m);
        }

        private void setEffort(String id, String effort) {
            dev.pointsman.gateway.registry.admin.RegistryModel m = modelRepo.findAll().stream()
                    .filter(r -> id.equals(r.getModelId())).findFirst().orElseThrow();
            java.util.Map<String, Object> caps = new java.util.HashMap<>(m.getCapabilities() == null ? Map.of() : m.getCapabilities());
            caps.put("reasoning_effort", effort);
            m.setCapabilities(caps);
            modelRepo.save(m);
            modelRegistry.reload();
        }

        private void setThinking(String id, String mode) {
            dev.pointsman.gateway.registry.admin.RegistryModel m = modelRepo.findAll().stream()
                    .filter(r -> id.equals(r.getModelId())).findFirst().orElseThrow();
            java.util.Map<String, Object> caps =
                    new java.util.HashMap<>(m.getCapabilities() == null ? Map.of() : m.getCapabilities());
            caps.remove("reasoning_effort");
            caps.put("thinking_mode", mode);
            m.setCapabilities(caps);
            modelRepo.save(m);
            modelRegistry.reload();
        }

        @SuppressWarnings("rawtypes")
        private ResponseEntity<Map> post(String model, String prompt) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(key);
            Map<String, Object> body = Map.of("model", model, "temperature", 0, "max_tokens", 64,
                    "messages", List.of(Map.of("role", "user", "content", prompt)), "stream", false);
            return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                    new HttpEntity<>(body, headers), Map.class);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private String content(ResponseEntity<Map> r) {
            assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
            List<Map> choices = (List<Map>) r.getBody().get("choices");
            return String.valueOf(((Map) choices.get(0).get("message")).get("content"));
        }

        private void handle(com.sun.net.httpserver.HttpExchange exchange) throws java.io.IOException {
            com.fasterxml.jackson.databind.JsonNode body = json.readTree(exchange.getRequestBody().readAllBytes());
            bodies.add(body);
            String model = body.path("model").asText();
            arrivals.computeIfAbsent(model, k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
            String hm = holdModel.get();
            if ((hm == null || hm.equals(model)) && holdNext.compareAndSet(true, false)) {
                arrived.countDown();
                try {
                    release.await(15, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else if (hm == null || hm.equals(model)) {
                // campaign 75 repair 1: while a SPECIFIC model is held, only that model's requests signal arrival - a
                // primary's instant 500 must not release the test before the leader has reached its fallback
                arrived.countDown();
            }
            byte[] out;
            int status;
            if (failing.contains(model)) {
                status = 500;
                out = "{\"error\":{\"message\":\"down\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            } else {
                status = 200;
                String text = "effort=" + (body.has("reasoning_effort") ? body.get("reasoning_effort").asText() : "none")
                        + " model=" + model;
                out = ("{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"" + model + "\","
                        + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"" + text
                        + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,"
                        + "\"total_tokens\":8}}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        }
    }
}
