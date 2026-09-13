package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.guardrail.Guardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.WorkspaceMembership;
import dev.pointsman.gateway.tenancy.WorkspaceMembershipRepository;
import dev.pointsman.gateway.tenancy.WorkspaceRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE FEATURE: a group holds a settings row - a team lead configuring their own team's guardrails,
 * end to end through real HTTP on both planes.
 *
 * <p><b>Control plane</b> - who may create the row. The workspace surface rides the SAME seam every
 * workspace-addressed endpoint uses ({@code WorkspaceScope}): a workspace's WORKSPACE_ADMIN writes
 * its row; the same account is refused on a sibling workspace (visible same-org → 403 at manage;
 * the anti-probe 404 for cross-org invisibility is {@code WorkspaceScopeSecurityTest}'s pin).
 *
 * <p><b>Data plane</b> - what the row does. A group row tightens beyond its tenant's row, and a
 * request from a credential IN that group gets the tighter value while a sibling group's credential
 * gets the tenant's. And a group-escalated OUTPUT rule triggers stream BUFFERING - the
 * {@code requiresStreamBuffering} decision resolves through the path, so the rule that will enforce
 * on the buffered body is the same rule that forced the buffering (leave that decision on the
 * string and the group's escalation would enforce without buffering - the mutation this suite
 * reddens).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=group-settings-row")
@ActiveProfiles("test")
class GroupSettingsRowApiTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    /** An OUTPUT probe that must see the full body (buffer-forcing) and redacts when it runs. */
    @TestConfiguration
    static class BufferProbe {
        @Bean
        Guardrail bufferProbe() {
            return new Guardrail() {
                @Override public String name() { return "buffer-probe"; }
                @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
                @Override public GuardrailMode mode() { return GuardrailMode.MONITOR; }
                @Override public boolean requiresBufferedStream() { return true; }
                @Override public GuardrailDecision inspect(GuardrailContext ctx) {
                    return GuardrailDecision.Redact.response(ctx.response(), 3);
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired AdminAccountRepository accounts;
    @Autowired WorkspaceMembershipRepository memberships;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;

    private UUID orgId;
    private UUID wsA;
    private UUID wsB;
    private String keyInA;
    private String keyInB;

    @BeforeEach
    void seed() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"reply"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-grp").done().install(providerRepo, modelRepo, modelRegistry);

        var org = admin.createOrganization("org-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE);
        orgId = org.getId();
        wsA = admin.createApp(orgId, "team-a-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE).getId();
        wsB = admin.createApp(orgId, "team-b-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE).getId();
        keyInA = admin.issueKey(new IdentityAdminService.KeySpec("a-key", null, wsA, orgId,
                IdentityAdminService.LimitSpec.NONE, List.of("m-grp"), null, null, KeyKind.SERVICE, null)).rawKey();
        keyInB = admin.issueKey(new IdentityAdminService.KeySpec("b-key", null, wsB, orgId,
                IdentityAdminService.LimitSpec.NONE, List.of("m-grp"), null, null, KeyKind.SERVICE, null)).rawKey();

        accounts.deleteAll();
        accounts.save(new AdminAccount("op", passwordEncoder.encode("pw"), Role.ADMIN));
        accounts.save(new AdminAccount("orgadmin", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgId));
        AdminAccount leadA = accounts.save(new AdminAccount("lead-a", passwordEncoder.encode("pw"), Role.VIEWER, orgId));
        memberships.save(new WorkspaceMembership(leadA.getId(), wsA, WorkspaceRole.WORKSPACE_ADMIN));
    }

    // ── who may create the row ────────────────────────────────────────────────

    @Test
    @DisplayName("the workspace's admin writes its row; the same account is refused on a sibling")
    void workspaceAdminWritesOwnRowOnly() {
        var own = putWorkspace("lead-a", wsA, "max-messages",
                Map.of("enabled", true, "mode", "enforce", "params", Map.of("max", 1)));
        assertThat(own.getStatusCode()).as("a team lead configures their own team. body: %s",
                own.getBody()).isEqualTo(HttpStatus.NO_CONTENT);

        var sibling = putWorkspace("lead-a", wsB, "max-messages",
                Map.of("enabled", true, "mode", "enforce", "params", Map.of("max", 1)));
        assertThat(sibling.getStatusCode())
                .as("same org, so the sibling is visible - but manage is the floor, and a "
                        + "sibling's lead is not in its manage set")
                .isEqualTo(HttpStatus.FORBIDDEN);

        // the row the lead wrote is readable back on the same surface - no write-only control
        List<?> view = rest.withBasicAuth("lead-a", "pw").exchange(
                url("/admin/control/guardrails/workspace?workspace=" + wsA),
                HttpMethod.GET, null, List.class).getBody();
        assertThat(view).hasSize(1);
        assertThat(((Map<?, ?>) view.get(0)).get("rule")).isEqualTo("max-messages");
    }

    // ── what the row does ─────────────────────────────────────────────────────

    @Test
    @DisplayName("a group row tightens beyond its tenant's: the group's credential gets the tighter value, a sibling's gets the tenant's")
    void groupRowTightensBeyondTenantForItsOwnCredentialsOnly() {
        // tenant ceiling 5 (org admin), group A ceiling 1 (its lead)
        assertThat(putTenant("orgadmin", "max-messages",
                Map.of("enabled", true, "mode", "enforce", "params", Map.of("max", 5)))
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(putWorkspace("lead-a", wsA, "max-messages",
                Map.of("enabled", true, "mode", "enforce", "params", Map.of("max", 1)))
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<String> inA = chat(keyInA, "two", "messages");
        assertThat(inA.getStatusCode().value())
                .as("team A's ceiling of 1 fires for team A's credential. body: %s", inA.getBody())
                .isEqualTo(400);
        assertThat(inA.getBody()).contains("guardrail_violation");

        ResponseEntity<String> inB = chat(keyInB, "two", "messages");
        assertThat(inB.getStatusCode().value())
                .as("team B lives under the tenant's 5 - team A's row is team A's. body: %s", inB.getBody())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("a group-escalated OUTPUT rule buffers the stream - the buffering decision resolves through the path")
    void groupEscalatedOutputRuleBuffersTheStream() {
        // team A escalates the buffer-forcing output probe monitor -> enforce; the tenant does not
        assertThat(putWorkspace("lead-a", wsA, "buffer-probe",
                Map.of("enabled", true, "mode", "enforce", "params", Map.of()))
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<String> inA = stream(keyInA, "stream me");
        assertThat(inA.getStatusCode().value()).as("body: %s", inA.getBody()).isEqualTo(200);
        assertThat(inA.getHeaders().getFirst("X-Guardrail-Result"))
                .as("BUFFERED: the output stage ran before the first byte and its redaction is "
                        + "disclosed - resolve the buffering decision by string and this is null "
                        + "(the escalation would enforce without buffering)")
                .isEqualTo("transformed=buffer-probe:3");

        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream").withBody("""
                        data: {"id":"c","object":"chat.completion.chunk","model":"m-grp","choices":[{"index":0,"delta":{"content":"reply"},"finish_reason":null}]}

                        data: {"id":"c","object":"chat.completion.chunk","model":"m-grp","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}

                        data: [DONE]

                        """)));
        ResponseEntity<String> inB = stream(keyInB, "stream me");
        assertThat(inB.getStatusCode().value()).isEqualTo(200);
        assertThat(inB.getBody()).contains("reply", "[DONE]").doesNotContain("\"error\"");
        assertThat(inB.getHeaders().getFirst("X-Guardrail-Result"))
                .as("team B streams LIVE: no escalation on its path, output rules don't run")
                .isNull();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    // ── the three-level projection (the team screen's read) ─────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> workspaceEffectiveRule(String user, UUID workspace, String rule) {
        java.util.List<Map<String, Object>> rows = rest.withBasicAuth(user, "pw").getForEntity(
                url("/admin/control/guardrails/workspace-effective?workspace=" + workspace),
                java.util.List.class).getBody();
        return rows.stream().filter(r -> rule.equals(r.get("rule"))).findFirst().orElseThrow();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("THE BINDING LEVEL COMES FROM THE RESOLVER'S OWN FOLDS: a team-tightened cap binds at team; a group mode row that moves nothing does NOT bind; untouched facets bind global")
    void threeLevelProjectionNamesTheBindingLevelPerFacet() {
        // the global floor is set to MONITOR explicitly (deterministic, whatever the shipped
        // default); the org upgrades to enforce (that move binds mode at organization); the
        // team's row carries enforce OVER the org's enforce, which changes nothing and must
        // not bind
        assertThat(rest.withBasicAuth("op", "pw").exchange(
                url("/admin/control/guardrails/max-messages"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("enabled", true, "mode", "monitor",
                        "params", Map.of("max", 100))), String.class)
                .getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(putTenant("orgadmin", "max-messages",
                Map.of("enabled", true, "mode", "enforce", "params", Map.of("max", 50)))
                .getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(putWorkspace("lead-a", wsA, "max-messages",
                Map.of("enabled", true, "mode", "enforce", "params", Map.of("max", 20)))
                .getStatusCode().is2xxSuccessful()).isTrue();

        Map<String, Object> row = workspaceEffectiveRule("lead-a", wsA, "max-messages");
        Map<String, Object> binding = (Map<String, Object>) row.get("binding");
        Map<String, Object> effective = (Map<String, Object>) row.get("effective");

        assertThat(((Map<String, Object>) binding.get("params")).get("max"))
                .as("the cap the team tightened binds at team").isEqualTo("team");
        assertThat(((Map<String, Object>) effective.get("params")).get("max")).isEqualTo(20);
        assertThat(binding.get("mode"))
                .as("a group enforce over an org enforce moves nothing - a raw-row comparison "
                        + "would say team; the prefix folds say organization")
                .isEqualTo("organization");
        assertThat(binding.get("enabled"))
                .as("nobody moved enabled").isEqualTo("global");
        // all three level views are present for the pair rendering
        assertThat((Map<String, Object>) row.get("tenant")).isNotNull();
        assertThat((Map<String, Object>) row.get("group")).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("an untouched rule inherits: no tenant or group row, every facet binding global, effective = the global floor")
    void untouchedRuleBindsGlobalEverywhere() {
        Map<String, Object> row = workspaceEffectiveRule("lead-a", wsA, "max-messages");
        Map<String, Object> binding = (Map<String, Object>) row.get("binding");
        assertThat(binding.get("enabled")).isEqualTo("global");
        assertThat(binding.get("mode")).isEqualTo("global");
        assertThat(row.get("tenant")).as("absent rows are null, not fabricated").isNull();
        assertThat(row.get("group")).isNull();
        assertThat(((Map<String, Object>) row.get("effective")).get("enabled"))
                .isEqualTo(((Map<String, Object>) row.get("global")).get("enabled"));
    }

    private ResponseEntity<String> putWorkspace(String user, UUID workspace, String rule, Map<String, Object> body) {
        return rest.withBasicAuth(user, "pw").exchange(
                url("/admin/control/guardrails/" + rule + "/workspace?workspace=" + workspace),
                HttpMethod.PUT, new HttpEntity<>(body), String.class);
    }

    private ResponseEntity<String> putTenant(String user, String rule, Map<String, Object> body) {
        return rest.withBasicAuth(user, "pw").exchange(
                url("/admin/control/guardrails/" + rule + "/tenant?org=" + orgId),
                HttpMethod.PUT, new HttpEntity<>(body), String.class);
    }

    private ResponseEntity<String> chat(String key, String... messages) {
        return call(key, Map.of("model", "m-grp", "messages", msgs(messages)));
    }

    private ResponseEntity<String> stream(String key, String... messages) {
        return call(key, Map.of("model", "m-grp", "stream", true, "messages", msgs(messages)));
    }

    private static List<Map<String, String>> msgs(String... messages) {
        return java.util.Arrays.stream(messages)
                .map(m -> Map.of("role", "user", "content", m)).toList();
    }

    private ResponseEntity<String> call(String key, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity(url("/v1/chat/completions"), new HttpEntity<>(body, headers), String.class);
    }

    private String url(String p) {
        return "http://localhost:" + port + p;
    }
}
