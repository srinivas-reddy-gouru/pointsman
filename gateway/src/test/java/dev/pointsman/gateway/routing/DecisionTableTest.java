package dev.pointsman.gateway.routing;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-1 — THE decision-table harness: §4 of the design doc as data, every row 1–9 + 12 × the
 * capability matrix where meaningful (~40 enumerated cases, no sampling). Each case builds its
 * OWN scope chain + registry state through the {@link PipelineFixtures} builders and asserts the
 * FULL contract: status + served body model + disclosure headers + error code — never just
 * "didn't throw".
 *
 * <p>Rows 10/11/13 — CLOSED in slice ② ({@code LadderIntegrationTest}: exhaustion 503 shape,
 * model_not_found failover + drift, capability_mismatch failover + drift). The blank→smart-tier variant of
 * row 1 is pinned by {@code SmartRoutingControllerTest} (smart routing is class-level config,
 * disabled here so the blank cases exercise default/cheapest deterministically).
 *
 * <p>The WireMock stub ECHOES the request's model (response templating), so asserting the
 * response body's {@code model} asserts what the gateway actually sent upstream.
 *
 * <p>REQ coverage exercised here: REQ-S2-02, REQ-S2-04, REQ-S2-05, REQ-S2-06, REQ-S2-08,
 * REQ-S3-01, REQ-S3-02, REQ-S3-03 (the matching ladder, first-hit-wins, over its rungs),
 * REQ-S3-04, REQ-S3-05, REQ-S3-06, REQ-S3-07, REQ-S3-08, REQ-S3-10 (the outcome object is the
 * sole export — the echo asserts what the boundary adapter sent, never the raw string), and
 * REQ-REG-01 (successor vs fallback separation at resolution).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Group config is immutable class-level CONFIG (not shared mutable state): one two-member
        // group for the tier/group rows; smart routing stays off (see class javadoc).
        "pointsman.routing.groups.grp-two.strategy=priority",
        "pointsman.routing.groups.grp-two.candidates[0].provider=openai",
        "pointsman.routing.groups.grp-two.candidates[0].model=m-cheap",
        "pointsman.routing.groups.grp-two.candidates[0].weight=1",
        "pointsman.routing.groups.grp-two.candidates[1].provider=openai",
        "pointsman.routing.groups.grp-two.candidates[1].model=m-vision",
        "pointsman.routing.groups.grp-two.candidates[1].weight=1",
})
@ActiveProfiles("test")
class DecisionTableTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true))
            .build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;

    /** One §4 case: its own registry + chain + request + the FULL expected contract. */
    record DecisionCase(
            String name,
            RegistryFixture registry,
            ScopeChainFixture chain,          // null = anonymous (all-INHERIT, REQ-S3-12)
            Consumer<ScopeChainFixture> policy,   // extra per-key policy (nullable)
            String model,                     // null/"" = blank
            boolean image,
            boolean bigPrompt,
            boolean stream,
            int expectStatus,
            String expectBodyModel,           // null = don't assert; "IN:a|b" = one of
            String expectResolutionContains,  // X-Model-Resolution contains (null = header absent)
            String expectErrorCode,           // error.code (null = success expected)
            String expectMissingCapability) { // X-Missing-Capability contains

        @Override
        public String toString() {
            return name;
        }
    }

    private static DecisionCase ok(String name, RegistryFixture reg, ScopeChainFixture chain,
                                   String model, String bodyModel, String resolution) {
        return new DecisionCase(name, reg, chain, null, model, false, false, false,
                200, bodyModel, resolution, null, null);
    }

    private static DecisionCase err(String name, RegistryFixture reg, ScopeChainFixture chain,
                                    String model, int status, String code) {
        return new DecisionCase(name, reg, chain, null, model, false, false, false,
                status, null, null, code, null);
    }

    // ── the ~40 enumerated cases ───────────────────────────────────────────────

    static Stream<DecisionCase> cases() {
        return Stream.of(
            // ═══ Row 2 — exact, ACTIVE, ∈ A* ═══
            ok("01 exact allowed (single-level key list)",
                    twoPlain(), ScopeChainFixture.chain().key("m-a", "m-b"), "m-a", "m-a", null),
            ok("02 exact allowed through multi-level intersection (org∩user)",
                    twoPlain(),
                    ScopeChainFixture.chain().org("m-a", "m-b").user("m-a").keyInherit(),
                    "m-a", "m-a", null),
            new DecisionCase("03 exact vision model + image request",
                    visionMix(), ScopeChainFixture.chain().key("m-vision", "m-txt"), null,
                    "m-vision", true, false, false, 200, "m-vision", null, null, null),
            new DecisionCase("04 named ALLOWED model lacking the capability → NO_CAPABLE, named (not DENIED)",
                    visionMix(), ScopeChainFixture.chain().key("m-txt", "m-vision"), null,
                    "m-txt", true, false, false, 400, null, null,
                    "no_capable_model_allowed", "image_input"),
            new DecisionCase("05 exact big-context model + long prompt",
                    contextMix(), ScopeChainFixture.chain().key("m-big", "m-small"), null,
                    "m-big", false, true, false, 200, "m-big", null, null, null),
            new DecisionCase("06 named model whose context window is too small → NO_CAPABLE",
                    contextMix(), ScopeChainFixture.chain().key("m-small", "m-big"), null,
                    "m-small", false, true, false, 400, null, null,
                    "no_capable_model_allowed", "context_window"),

            // ═══ Row 3 — exact, DEPRECATED: still serves (RFC headers are S10) ═══
            ok("07 deprecated model still serves",
                    RegistryFixture.registry()
                            .model("m-dep").lifecycle(Lifecycle.DEPRECATED).done(),
                    ScopeChainFixture.chain().key("m-dep"), "m-dep", "m-dep", null),

            // ═══ Row 4 — exact RETIRED with successor ═══
            ok("08 retired name serves its successor (inheritance on)",
                    retiredPair(), ScopeChainFixture.chain().key("m-old"),
                    "m-old", "m-new", "retired->successor"),
            ok("09 duplicate collapse: successor also granted directly",
                    retiredPair(), ScopeChainFixture.chain().key("m-old", "m-new"),
                    "m-old", "m-new", "retired->successor"),
            // N-1: an ALIAS of the retired model must reach the successor exactly like the canonical
            // id (row 08). Pre-fix, successorOf() read models().get(requested) RAW — the alias never
            // resolved, so the same retired model 403'd or redirected depending only on which NAME the
            // caller used. Mutation: make successorOf() read raw again → this row reddens.
            ok("09b N-1: alias of the retired model serves the successor like its canonical id",
                    retiredPairWithAlias(), ScopeChainFixture.chain().key("m-old"),
                    "m-old-nick", "m-new", "retired->successor"),

            // ═══ Row 5 — RETIRED without applicable successor ═══
            err("10 all-retired key → 403 all_allowed_models_retired",
                    RegistryFixture.registry()
                            .model("m-old").lifecycle(Lifecycle.RETIRED)
                            .model("m-live").done(),
                    ScopeChainFixture.chain().key("m-old"),
                    "m-old", 403, "all_allowed_models_retired"),
            ok("11a retired entry drops; sibling grant still serves",
                    RegistryFixture.registry()
                            .model("m-old").lifecycle(Lifecycle.RETIRED)
                            .model("m-b").done(),
                    ScopeChainFixture.chain().key("m-old", "m-b"), "m-b", "m-b", null),
            err("11b naming the dropped retired entry → row-7 treatment (403)",
                    RegistryFixture.registry()
                            .model("m-old").lifecycle(Lifecycle.RETIRED)
                            .model("m-b").done(),
                    ScopeChainFixture.chain().key("m-old", "m-b"),
                    "m-old", 403, "model_not_allowed"),

            // ═══ Row 6 — alias / typo / normalized → ∈ A* ═══
            ok("12 alias into allowed",
                    RegistryFixture.registry()
                            .model("m-canon").alias("m-nick").model("m-b").done(),
                    ScopeChainFixture.chain().key("m-canon"), "m-nick", "m-canon", "alias"),
            ok("13 version-suffix prefix typo into allowed (the pinned regression)",
                    RegistryFixture.registry().model("m-canon-4-5").done(),
                    ScopeChainFixture.chain().key("m-canon-4-5"),
                    "m-canon-4-5-6", "m-canon-4-5", "prefix"),
            ok("14 normalized (case + whitespace)",
                    twoPlain(), ScopeChainFixture.chain().key("m-a", "m-b"),
                    " M-A ", "m-a", "normalized"),
            new DecisionCase("15 alias resolves to allowed-but-incapable → NO_CAPABLE, named",
                    RegistryFixture.registry()
                            .model("m-txt").alias("m-nick")
                            .model("m-vision").vision(true).done(),
                    ScopeChainFixture.chain().key("m-txt", "m-vision"), null,
                    "m-nick", true, false, false, 400, null, null,
                    "no_capable_model_allowed", "image_input"),

            // ═══ Rows 7 + 9 — evident intent outside A* ═══
            err("16 valid catalog model, not granted → 403",
                    twoPlain(), ScopeChainFixture.chain().key("m-a"),
                    "m-b", 403, "model_not_allowed"),
            err("17 alias into a disallowed model → 403",
                    RegistryFixture.registry()
                            .model("m-x").alias("m-nick").model("m-a").done(),
                    ScopeChainFixture.chain().key("m-a"),
                    "m-nick", 403, "model_not_allowed"),
            err("18 prefix typo into a DISALLOWED family → 403, never laundered (inv. 5)",
                    RegistryFixture.registry()
                            .model("m-x-4-5").model("m-a").done(),
                    ScopeChainFixture.chain().key("m-a"),
                    "m-x-4-5-6", 403, "model_not_allowed"),
            new DecisionCase("19 on-denied: substitute converts DENIED into disclosed fallback",
                    twoPlain(), ScopeChainFixture.chain().key("m-a"),
                    chain -> { }, // policy applied post-issue via admin (see runner: substitute key)
                    "m-b", false, false, false, 200, "m-a", "substituted", null, null),
            err("30 deliberately-excluded exact name (row 9) → 403",
                    RegistryFixture.registry().model("m-a").model("m-b").model("m-c").done(),
                    ScopeChainFixture.chain().key("m-a", "m-c"),
                    "m-b", 403, "model_not_allowed"),

            // ═══ Row 8 — unresolvable ═══
            ok("20 unresolvable garbage ≡ blank: smart-routes with disclosure",
                    twoPriced(), null, "zzz-not-a-model-9000", "m-cheap", "fallback"),
            new DecisionCase("21 unresolvable under resolve-only → 400 model_unresolvable",
                    twoPriced(), ScopeChainFixture.chain().key("m-cheap"),
                    chain -> { }, // resolve-only key policy (runner)
                    "zzz-not-a-model", false, false, false, 400, null, null,
                    "model_unresolvable", null),
            new DecisionCase("22 alias under reject mode → 400 (only exact ids accepted)",
                    RegistryFixture.registry().model("m-canon").alias("m-nick").done(),
                    ScopeChainFixture.chain().key("m-canon"),
                    chain -> { }, // reject key policy (runner)
                    "m-nick", false, false, false, 400, null, null,
                    "model_unresolvable", null),
            new DecisionCase("23 exact id under reject mode still serves",
                    RegistryFixture.registry().model("m-canon").alias("m-nick").done(),
                    ScopeChainFixture.chain().key("m-canon"),
                    chain -> { }, // reject key policy (runner)
                    "m-canon", false, false, false, 200, "m-canon", null, null, null),

            // ═══ Row 1 — blank ═══
            ok("24 blank → key default (in E(r))",
                    twoPriced(), ScopeChainFixture.chain().key("m-cheap", "m-pricey")
                            .defaultModel("m-pricey"),
                    "", "m-pricey", "default"),
            new DecisionCase("25 blank + image: text-only default SKIPPED, vision member serves",
                    visionMixPriced(), ScopeChainFixture.chain().key("m-txt", "m-vision")
                            .defaultModel("m-txt"),
                    null, "", true, false, false, 200, "m-vision", "smart", null, null),
            ok("26 blank, no default → cheapest eligible (never 400, inv. 6)",
                    twoPriced(), null, "", "m-cheap", "smart"),
            new DecisionCase("27 blank + image, anonymous → cheapest VISION-capable member",
                    visionMixPriced(), null, null,
                    "", true, false, false, 200, "m-vision", "smart", null, null),
            ok("34 whitespace-only model ≡ blank",
                    twoPriced(), null, "   ", "m-cheap", "smart"),
            ok("39 blank → key default via ALIAS (alias-tolerant default)",
                    RegistryFixture.registry()
                            .model("m-canon").alias("m-nick").price("5", "5")
                            .model("m-cheap").price("1", "1").done(),
                    ScopeChainFixture.chain().key("m-canon", "m-cheap").defaultModel("m-nick"),
                    "", "m-canon", "default"),
            new DecisionCase("40 blank + huge prompt: small-context model excluded though cheaper",
                    contextMixPriced(), null, null,
                    "", false, true, false, 200, "m-big", "smart", null, null),

            // ═══ Row 12 — E(r) = ∅ ═══
            new DecisionCase("28 image to a text-only allow-list → 400 + X-Missing-Capability",
                    visionMix(), ScopeChainFixture.chain().key("m-txt"), null,
                    "", true, false, false, 400, null, null,
                    "no_capable_model_allowed", "image_input"),
            new DecisionCase("29 context floor empties E(r) → 400 no_capable",
                    RegistryFixture.registry().model("m-small").context(50).done(),
                    ScopeChainFixture.chain().key("m-small"), null,
                    "", false, true, false, 400, null, null,
                    "no_capable_model_allowed", "context_window"),

            // ═══ Tier / group names ═══
            new DecisionCase("31 group name serves a member (exact intent, no rewrite header)",
                    visionMixPriced(), null, null,
                    "grp-two", false, false, false, 200, "IN:m-cheap|m-vision", null, null, null),
            ok("32 group narrowed by the allow-list to its one granted member",
                    visionMixPriced(), ScopeChainFixture.chain().key("m-vision"),
                    "grp-two", "m-vision", null),
            ok("33 group emptied by the allow-list falls back within A* (disclosed)",
                    RegistryFixture.registry()
                            .model("m-a").price("1", "1")
                            .model("m-cheap").model("m-vision").done(),
                    ScopeChainFixture.chain().key("m-a"),
                    "grp-two", "m-a", "fallback"),

            // ═══ Intersection algebra (REQ-S2-02/06b/07) ═══
            err("35 disjoint levels → 403 allowlist_intersection_empty",
                    twoPlain(), ScopeChainFixture.chain().org("m-a").key("m-b"),
                    "m-a", 403, "allowlist_intersection_empty"),
            err("36 a lower level cannot widen: key grant absent from org set → 403",
                    twoPlain(), ScopeChainFixture.chain().org("m-a").key("m-a", "m-b"),
                    "m-b", 403, "model_not_allowed"),
            ok("37 INHERIT is the identity: absent levels drop out",
                    twoPlain(), ScopeChainFixture.chain().org("m-a", "m-b").keyInherit(),
                    "m-b", "m-b", null),

            // ═══ Streaming variant ═══
            new DecisionCase("38 exact allowed, streaming",
                    twoPlain(), ScopeChainFixture.chain().key("m-a"), null,
                    "m-a", false, false, true, 200, null, null, null, null)
        );
    }

    // shared registry shapes (each call builds a FRESH fixture — no shared mutable state)
    private static RegistryFixture twoPlain() {
        return RegistryFixture.registry().model("m-a").model("m-b").done();
    }

    private static RegistryFixture twoPriced() {
        return RegistryFixture.registry()
                .model("m-cheap").price("1", "1")
                .model("m-pricey").price("9", "9").done();
    }

    private static RegistryFixture visionMix() {
        return RegistryFixture.registry()
                .model("m-txt")
                .model("m-vision").vision(true).done();
    }

    private static RegistryFixture visionMixPriced() {
        return RegistryFixture.registry()
                .model("m-cheap").price("1", "1")
                .model("m-txt").price("2", "2")
                .model("m-vision").vision(true).price("5", "5").done();
    }

    private static RegistryFixture contextMix() {
        return RegistryFixture.registry()
                .model("m-small").context(50)
                .model("m-big").context(200_000).done();
    }

    private static RegistryFixture contextMixPriced() {
        return RegistryFixture.registry()
                .model("m-small").context(50).price("1", "1")
                .model("m-big").context(200_000).price("9", "9").done();
    }

    private static RegistryFixture retiredPair() {
        return RegistryFixture.registry()
                .model("m-new").family("m-fam")
                .model("m-old").lifecycle(Lifecycle.RETIRED).successor("m-new").family("m-fam")
                .done();
    }

    /** N-1: the retired pair with an alias on the RETIRED model — the name shape that used to 403. */
    private static RegistryFixture retiredPairWithAlias() {
        return RegistryFixture.registry()
                .model("m-new").family("m-fam")
                .model("m-old").alias("m-old-nick").lifecycle(Lifecycle.RETIRED).successor("m-new").family("m-fam")
                .done();
    }

    // ── the runner: FULL contract per case ─────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("§4 decision table")
    void decisionTable(DecisionCase c) throws Exception {
        stubEchoProvider();
        c.registry().install(providerRepo, modelRepo, modelRegistry);

        String bearer = null;
        if (c.chain() != null) {
            bearer = c.chain().issue(admin);
            applyCasePolicy(c, bearer);
        }

        ResponseEntity<String> response = send(c, bearer);

        assertThat(response.getStatusCode().value())
                .as("[%s] status (body: %s)", c.name(), response.getBody())
                .isEqualTo(c.expectStatus());

        if (c.expectBodyModel() != null && !c.stream()) {
            String served = com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
                    .readTree(response.getBody()).path("model").asText();
            if (c.expectBodyModel().startsWith("IN:")) {
                assertThat(c.expectBodyModel().substring(3).split("\\|"))
                        .as("[%s] served model one of", c.name())
                        .contains(served);
            } else {
                assertThat(served).as("[%s] served model (body = served, inv. 3)", c.name())
                        .isEqualTo(c.expectBodyModel());
            }
        }
        String resolution = response.getHeaders().getFirst("X-Model-Resolution");
        if (c.expectResolutionContains() != null) {
            assertThat(resolution).as("[%s] X-Model-Resolution", c.name())
                    .isNotNull().contains(c.expectResolutionContains());
        } else if (c.expectStatus() == 200) {
            assertThat(resolution).as("[%s] exact intent ⇒ no rewrite header", c.name()).isNull();
        }
        if (c.expectErrorCode() != null) {
            assertThat(response.getBody()).as("[%s] error.code", c.name())
                    .contains("\"" + c.expectErrorCode() + "\"");
        }
        if (c.expectMissingCapability() != null) {
            assertThat(response.getHeaders().getFirst("X-Missing-Capability"))
                    .as("[%s] X-Missing-Capability", c.name())
                    .isNotNull().contains(c.expectMissingCapability());
        }
        if (c.model() != null && !c.model().isBlank()) {
            assertThat(response.getHeaders().getFirst("X-Requested-Model"))
                    .as("[%s] X-Requested-Model echoes the raw input", c.name())
                    .isEqualTo(c.model().strip());
        }
    }

    /** Cases 19/21/22/23 carry per-key resolution policy — applied via the real admin API. */
    private void applyCasePolicy(DecisionCase c, String bearer) {
        String name = c.name();
        java.util.UUID keyId = lastIssuedKeyId();
        if (name.startsWith("19")) {
            admin.updateKeyPolicy(keyId, null, null, "substitute", null);
        } else if (name.startsWith("21")) {
            admin.updateKeyPolicy(keyId, null, "resolve-only", null, null);
        } else if (name.startsWith("22") || name.startsWith("23")) {
            admin.updateKeyPolicy(keyId, null, "reject", null, null);
        }
    }

    @Autowired dev.pointsman.gateway.identity.ApiKeyRepository apiKeys;

    /** Each case issues exactly one fresh key; the newest row is that case's key. */
    private java.util.UUID lastIssuedKeyId() {
        return apiKeys.findAll().stream()
                .max(java.util.Comparator.comparing(dev.pointsman.gateway.identity.ApiKey::getCreatedAt))
                .orElseThrow().getId();
    }

    private void stubEchoProvider() {
        providerMock.resetAll();
        // Streaming stub matched by the BODY's stream:true (priority 1 — checked first); the sync
        // echo (priority 2) takes everything else. Matching on Accept is ambiguous: the sync
        // RestClient path can accept event-stream too.
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .atPriority(1)
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock
                        .matchingJsonPath("$.stream", com.github.tomakehurst.wiremock.client.WireMock.equalTo("true")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\","
                                + "\"model\":\"{{jsonPath request.body '$.model'}}\",\"choices\":"
                                + "[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                                + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
                        .withTransformers("response-template")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .atPriority(2)
                .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"id":"c-echo","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"echoed"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":7,"completion_tokens":3,"total_tokens":10}}""")
                .withTransformers("response-template")));
    }

    private ResponseEntity<String> send(DecisionCase c, String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        Object content = c.image()
                ? List.of(Map.of("type", "text", "text", uniquePrompt(c)),
                          Map.of("type", "image_url", "image_url", Map.of("url", "https://x/img.png")))
                : (c.bigPrompt() ? "long ".repeat(600) + uniquePrompt(c) : uniquePrompt(c));
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        if (c.model() != null) {
            body.put("model", c.model());
        }
        body.put("messages", List.of(Map.of("role", "user", "content", content)));
        if (c.stream()) {
            body.put("stream", true);
        }
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
    }

    private static String uniquePrompt(DecisionCase c) {
        return "decision case " + c.name() + " " + java.util.UUID.randomUUID();
    }
}
