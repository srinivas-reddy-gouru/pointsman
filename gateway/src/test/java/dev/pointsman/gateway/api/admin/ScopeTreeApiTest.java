package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.ApiKeyRepository;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arc A: the tree becomes authorable, and the delegation rule is enforced where it is the only
 * enforcement there is.
 *
 * <p>These endpoints are the first surface where the scope tree is the ONLY decider - no
 * ControlPlaneAuthz seam, no old-world fallback. The bootstrap idiom below works because the
 * dual-write listener projects every saved account: a global ADMIN account becomes a principal
 * holding OWNER at the platform root (creating the root if needed), which is exactly the
 * operator the design's cast list describes.
 *
 * <p>Depth policy under test is max-depth-below-tenant=4 so one chain exercises all three
 * behaviours: depth 3 creates silently, depth 4 creates WITH the advisory warning (above 3),
 * depth 5 refuses naming the property.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class ScopeTreeApiTest {

    @DynamicPropertySource
    static void depthPolicy(DynamicPropertyRegistry registry) {
        registry.add("pointsman.scopes.max-depth-below-tenant", () -> "4");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired ApiKeyRepository keys;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired dev.pointsman.gateway.core.store.CoreStore core;

    @BeforeEach
    void seed() {
        keys.deleteAll();
        accounts.deleteAll();
        // The CORE tables outlive the old-world cleanup, and the scope table self-references, so
        // children go first - a leaf-first loop, not a single DELETE that trips its own FK.
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        int removed;
        do {
            removed = jdbc.update("delete from scopes where id not in "
                    + "(select parent_id from scopes where parent_id is not null)");
        } while (removed > 0);
        // Saving fires the dual-write listener: principal + OWNER at the root, root created if absent.
        accounts.save(new AdminAccount("operator", passwordEncoder.encode("op-pw"), Role.ADMIN));
        // A colleague with NO grants at all: VIEWER with no org is V25-unprojectable as a grant,
        // so raj gets a principal and nothing else - grants come from the API under test.
        accounts.save(new AdminAccount("raj", passwordEncoder.encode("raj-pw"), Role.VIEWER));
        accounts.save(new AdminAccount("meera", passwordEncoder.encode("meera-pw"), Role.VIEWER));
    }

    private TestRestTemplate operator() { return rest.withBasicAuth("operator", "op-pw"); }
    private TestRestTemplate raj()      { return rest.withBasicAuth("raj", "raj-pw"); }

    private String url(String path) { return "http://localhost:" + port + path; }

    @SuppressWarnings("unchecked")
    private String createScope(TestRestTemplate as, String parentId, String name, String slug,
                               int expectStatus, String expectKind, boolean expectWarning) {
        ResponseEntity<Map> res = as.postForEntity(url("/admin/scopes"),
                Map.of("parent_id", parentId, "name", name, "slug", slug), Map.class);
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(expectStatus);
        if (expectStatus != 201) {
            return null;
        }
        Map<String, Object> body = res.getBody();
        if (expectKind != null) {
            assertThat(body.get("kind")).isEqualTo(expectKind);
        }
        List<String> warnings = (List<String>) body.get("warnings");
        if (expectWarning) {
            assertThat(warnings).as("depth above three must warn, with the reason").isNotEmpty();
            assertThat(warnings.get(0)).contains("levels below its tenant");
        } else {
            assertThat(warnings).as("no advisory expected at this depth").isNull();
        }
        return (String) body.get("id");
    }

    private String rootId() {
        ResponseEntity<Map> root = operator().getForEntity(url("/admin/scopes/root"), Map.class);
        assertThat(root.getStatusCode().value()).isEqualTo(200);
        return (String) root.getBody().get("id");
    }

    @Test
    void pagedScopeSearchAndPathDoNotExposeAnotherTenant() {
        String root = rootId();
        Map ownOrg = operator().postForEntity(url("/admin/organizations"),Map.of("name","Own"),Map.class).getBody();
        var orgId = java.util.UUID.fromString(ownOrg.get("id").toString());
        String own = dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId).toString();
        String foreign = createScope(operator(), root, "Foreign", "foreign", 201, "TENANT", false);
        String leaf = createScope(operator(), own, "Needle_%日本", "needle", 201, "GROUP", false);
        accounts.save(new AdminAccount("scoped",passwordEncoder.encode("scope-pw"),Role.VIEWER,orgId));
        var scoped=rest.withBasicAuth("scoped","scope-pw");
        assertThat(scoped.getForEntity(url("/admin/scopes/" + own + "/children?descendants=true&search=Needle"), Map.class).getBody().toString()).contains(leaf);
        assertThat(scoped.getForEntity(url("/admin/scopes/" + leaf + "/path"), List.class).getBody()).hasSize(3);
        assertThat(scoped.getForEntity(url("/admin/scopes/" + foreign + "/children"), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(scoped.getForEntity(url("/admin/scopes/" + foreign + "/path"), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(scoped.getForEntity(url("/admin/scopes/" + own + "/children?page=-1"), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("four levels deep, kind from position, warn above three, refuse past the config")
    void theTreeGoesDeepAndDepthIsPolicyNotSchema() {
        String root = rootId();

        // Kind follows position: under the root a scope IS a tenant, whatever the caller thinks.
        String company = createScope(operator(), root, "Apple", "apple", 201, "TENANT", false);
        String team = createScope(operator(), company, "Health", "health", 201, "GROUP", false);
        String project = createScope(operator(), team, "Summarizer", "summarizer", 201, "GROUP", false);
        String subproject = createScope(operator(), project, "Ingest", "ingest", 201, "GROUP", false);

        // Depth 4 below the tenant: allowed by the configured 4, but above the advisory 3 - warns.
        String deep = createScope(operator(), subproject, "Parser", "parser", 201, "GROUP", true);

        // Depth 5: past the configured maximum - refused, naming the property so the operator
        // knows it is a number to raise rather than a wall to accept.
        ResponseEntity<Map> refused = operator().postForEntity(url("/admin/scopes"),
                Map.of("parent_id", deep, "name", "Too Deep", "slug", "too-deep"), Map.class);
        assertThat(refused.getStatusCode().value()).isEqualTo(400);
        assertThat(refused.getBody().toString()).contains("pointsman.scopes.max-depth-below-tenant");

        // The tree read returns the whole shape, five levels of it.
        ResponseEntity<Map> tree = operator().getForEntity(url("/admin/scopes/" + company + "/tree"), Map.class);
        assertThat(tree.getStatusCode().value()).isEqualTo(200);
        assertThat(tree.getBody().toString()).contains("Summarizer").contains("Parser");
    }

    @Test
    @DisplayName("sibling slugs cannot collide; different parents may reuse a slug")
    void slugsAreUniqueAmongSiblingsOnly() {
        String root = rootId();
        String company = createScope(operator(), root, "Apple", "apple", 201, "TENANT", false);
        createScope(operator(), company, "Maps", "maps", 201, "GROUP", false);

        ResponseEntity<Map> collision = operator().postForEntity(url("/admin/scopes"),
                Map.of("parent_id", company, "name", "Maps Two", "slug", "maps"), Map.class);
        assertThat(collision.getStatusCode().value()).isEqualTo(400);
        assertThat(collision.getBody().toString()).contains("slug");

        String other = createScope(operator(), root, "Beta Corp", "beta", 201, "TENANT", false);
        createScope(operator(), other, "Their Maps", "maps", 201, "GROUP", false);
    }

    @Test
    @DisplayName("THE DELEGATION RULE: an ADMIN cannot grant OWNER, and cannot out-grant their strength")
    void theDelegationRuleHolds() {
        String root = rootId();
        String company = createScope(operator(), root, "Apple", "apple", 201, "TENANT", false);
        String rajId = accounts.findByUsername("raj").orElseThrow().getId().toString();
        String meeraId = accounts.findByUsername("meera").orElseThrow().getId().toString();

        // The operator (OWNER at root) may grant ADMIN at the root - platform staff live there.
        ResponseEntity<Map> granted = operator().postForEntity(url("/admin/scopes/" + root + "/grants"),
                Map.of("principal_id", rajId, "role", "ADMIN"), Map.class);
        assertThat(granted.getStatusCode().value()).as("body: %s", granted.getBody()).isEqualTo(201);

        // Raj (ADMIN at root) may grant DOWNWARD, strictly below his own strength (review 8.20).
        ResponseEntity<Map> viewer = raj().postForEntity(url("/admin/scopes/" + root + "/grants"),
                Map.of("principal_id", meeraId, "role", "VIEWER"), Map.class);
        assertThat(viewer.getStatusCode().value()).as("body: %s", viewer.getBody()).isEqualTo(201);

        // Raj may NOT grant OWNER anywhere: above his strongest role. Without this refusal an
        // ADMIN promotes themselves and the hierarchy is decorative - the arc's own words.
        ResponseEntity<Map> escalation = raj().postForEntity(url("/admin/scopes/" + root + "/grants"),
                Map.of("principal_id", rajId, "role", "OWNER"), Map.class);
        assertThat(escalation.getStatusCode())
                .as("an ADMIN granting OWNER must be refused; body: %s", escalation.getBody())
                .isEqualTo(HttpStatus.FORBIDDEN);
        // The refusal's WORDS must reach the wire: the global handler flattens
        // AccessDeniedException to a bare "Access denied", so the controller throws
        // AdminException instead. The live demo prints this message verbatim.
        assertThat(escalation.getBody().toString())
                .as("the delegation refusal must explain itself, not flatten to 'Access denied'")
                .contains("strictly below");   // re-derived 2026-09-05: 8.20 made the rule strictly below

        // A duplicate grant is a client conflict (409), not an upstream failure (502): the
        // store's IllegalStateException is translated at the door with its message intact.
        ResponseEntity<Map> duplicate = operator().postForEntity(url("/admin/scopes/" + root + "/grants"),
                Map.of("principal_id", rajId, "role", "ADMIN"), Map.class);
        assertThat(duplicate.getStatusCode().value())
                .as("body: %s", duplicate.getBody()).isEqualTo(409);
        assertThat(duplicate.getBody().toString()).contains("alive grant already exists");

        // And design 1.3 at the write: a platform principal granted INSIDE a tenant would be a
        // grant the wall nullifies on every decision - refused at the door, naming both sides.
        ResponseEntity<Map> spanning = operator().postForEntity(url("/admin/scopes/" + company + "/grants"),
                Map.of("principal_id", rajId, "role", "ADMIN"), Map.class);
        assertThat(spanning.getStatusCode().value()).isEqualTo(400);
        assertThat(spanning.getBody().toString()).contains("may not span tenants");

        // A principal IN the tenant is granted there normally - tenants match, the wall agrees.
        var sarah = core.createPrincipal(dev.pointsman.gateway.core.principal.PrincipalRef.Kind.HUMAN,
                java.util.UUID.fromString(company), "Sarah", null, java.time.Instant.now());
        ResponseEntity<Map> inTenant = operator().postForEntity(url("/admin/scopes/" + company + "/grants"),
                Map.of("principal_id", sarah.id().toString(), "role", "ADMIN"), Map.class);
        assertThat(inTenant.getStatusCode().value()).as("body: %s", inTenant.getBody()).isEqualTo(201);
    }

    @Test
    @DisplayName("revocation carries the same standing as granting")
    void revocationIsDelegationToo() {
        String root = rootId();
        String rajId = accounts.findByUsername("raj").orElseThrow().getId().toString();
        String meeraId = accounts.findByUsername("meera").orElseThrow().getId().toString();

        operator().postForEntity(url("/admin/scopes/" + root + "/grants"),
                Map.of("principal_id", rajId, "role", "ADMIN"), Map.class);
        ResponseEntity<Map> viewer = raj().postForEntity(url("/admin/scopes/" + root + "/grants"),
                Map.of("principal_id", meeraId, "role", "VIEWER"), Map.class);
        String grantId = (String) viewer.getBody().get("id");

        // Within his standing, both directions: raj granted it, raj may revoke it.
        assertThat(raj().exchange(url("/admin/scopes/grants/" + grantId),
                org.springframework.http.HttpMethod.DELETE, null, Map.class).getStatusCode().value())
                .isEqualTo(204);

        // The operator's OWNER at the root is beyond raj's reach - revoking it would BE an
        // escalation, by subtraction instead of addition.
        String operatorId = accounts.findByUsername("operator").orElseThrow().getId().toString();
        ResponseEntity<List> rootGrants = operator().getForEntity(url("/admin/scopes/" + root + "/grants"), List.class);
        String ownerGrantId = null;
        for (Object g : rootGrants.getBody()) {
            Map<String, Object> row = (Map<String, Object>) g;
            if (operatorId.equals(row.get("principal_id")) && "OWNER".equals(row.get("role"))) {
                ownerGrantId = (String) row.get("id");
            }
        }
        assertThat(ownerGrantId).isNotNull();
        assertThat(raj().exchange(url("/admin/scopes/grants/" + ownerGrantId),
                org.springframework.http.HttpMethod.DELETE, null, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("grants are listed at their scope, and reading requires standing on the path")
    void grantsAreListedAndReadsAreGated() {
        String root = rootId();
        String company = createScope(operator(), root, "Apple", "apple", 201, "TENANT", false);
        String rajId = accounts.findByUsername("raj").orElseThrow().getId().toString();

        // Raj holds nothing anywhere: even READING the tree is refused, because a native surface
        // with no fallback refuses by default rather than defaulting open.
        assertThat(raj().getForEntity(url("/admin/scopes/" + company + "/tree"), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // VIEWER at the ROOT is platform-staff reading: the wall admits a root grant everywhere.
        ResponseEntity<Map> granted = operator().postForEntity(url("/admin/scopes/" + root + "/grants"),
                Map.of("principal_id", rajId, "role", "VIEWER"), Map.class);
        assertThat(granted.getStatusCode().value()).as("grant body: %s", granted.getBody()).isEqualTo(201);

        assertThat(raj().getForEntity(url("/admin/scopes/" + company + "/tree"), Map.class)
                .getStatusCode().value()).isEqualTo(200);
        ResponseEntity<List> grants = raj().getForEntity(url("/admin/scopes/" + root + "/grants"), List.class);
        assertThat(grants.getStatusCode().value()).isEqualTo(200);
        assertThat(grants.getBody()).hasSize(2);   // the operator's OWNER and raj's VIEWER
    }

    @Test
    @DisplayName("budgets attach at any depth, clamp against REAL ancestors, and the preview names what binds")
    void rulesAttachAtDepthAndThePreviewNamesTheBindingLevel() {
        String root = rootId();
        String company = createScope(operator(), root, "Apple", "apple", 201, "TENANT", false);
        String team = createScope(operator(), company, "Health", "health", 201, "GROUP", false);
        String project = createScope(operator(), team, "Summarizer", "summarizer", 201, "GROUP", false);

        // Budgets tightening as they descend, written through the scope-addressed door.
        assertThat(rule(company, "1000")).isEqualTo(201);
        assertThat(rule(team, "600")).isEqualTo(201);
        assertThat(rule(project, "200")).isEqualTo(201);

        // SCOPE TOTALS STACK, by ruling: an unqualified rule counts by its own scope, so a
        // subproject's 900 under a project's 200 is two independent totals, both checked - the
        // 200 still refuses first at enforcement, and no honesty clamp compares them. The first
        // version of this test expected a refusal here; the engine's ruled semantics say store.
        String subproject = createScope(operator(), project, "Ingest", "ingest", 201, "GROUP", false);
        ResponseEntity<Map> stacked = operator().postForEntity(url("/admin/scopes/" + subproject + "/rules"),
                ruleBody("900"), Map.class);
        assertThat(stacked.getStatusCode().value()).as("body: %s", stacked.getBody()).isEqualTo(201);

        // COMPOSABLE rules are where the tree clamp is load-bearing: a per-principal budget has
        // the same identity wherever the request came from, so a looser child WOULD be recorded
        // and never applied - refused, naming the binding ancestor's level and rule.
        assertThat(operator().postForEntity(url("/admin/scopes/" + team + "/rules"),
                perPrincipalBody("50"), Map.class).getStatusCode().value()).isEqualTo(201);
        ResponseEntity<Map> loosened = operator().postForEntity(url("/admin/scopes/" + subproject + "/rules"),
                perPrincipalBody("90"), Map.class);
        assertThat(loosened.getStatusCode().value())
                .as("body: %s", loosened.getBody()).isEqualTo(400);
        assertThat(loosened.getBody().toString())
                .as("the refusal names the ancestor whose rule binds")
                .contains("exceeds the");

        // The preview walks the path and names the level that binds: the PROJECT's 200, because
        // enforcement is min-wins across independent levels.
        ResponseEntity<Map> preview = operator().getForEntity(
                url("/admin/scopes/" + project + "/limits/preview"), Map.class);
        assertThat(preview.getStatusCode().value()).isEqualTo(200);
        String body = preview.getBody().toString();
        assertThat(body).contains("Summarizer").contains("Health").contains("Apple");
        List<Map<String, Object>> binding = (List<Map<String, Object>>) preview.getBody().get("binding");
        assertThat(binding).as("one amount was configured, one binding expected").hasSize(1);
        assertThat(binding.get(0).get("scope_id")).isEqualTo(project);
        assertThat(binding.get(0).get("value")).isEqualTo("200");
        assertThat(binding.get(0).get("scope_name")).isEqualTo("Summarizer");
    }

    @Test
    void scopeMetadataPagesAndSummaryKeepCompleteInheritanceWithoutPayloadLists() {
        String root=rootId();String tenant=createScope(operator(),root,"Scale","scale",201,"TENANT",false);
        assertThat(rule(tenant,"600")).isEqualTo(201);
        for(int n=0;n<61;n++) {
            jdbc.update("insert into limit_rules(id,scope_id,applies_when,count_by,amount,budget,window_kind,window_count,window_unit,anchor_zone,anchor_reset_time,anchor_day,action,action_applies_to,action_duration_seconds,degrade_to) select ?,scope_id,?,count_by,amount,budget,window_kind,window_count,window_unit,anchor_zone,anchor_reset_time,anchor_day,action,action_applies_to,action_duration_seconds,degrade_to from limit_rules where scope_id=? limit 1",java.util.UUID.randomUUID(),"{\"model\":\"sample-"+n+"\"}",java.util.UUID.fromString(tenant));
        }
        String path="/admin/scopes/"+tenant;
        var rows=operator().getForEntity(url(path+"/rules/page?size=25&page=2"),Map.class);
        assertThat(rows.getStatusCode()).as("%s",rows.getBody()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>)rows.getBody().get("items")).hasSize(12);
        assertThat(rows.getBody().get("total")).isEqualTo(62);
        var summary=operator().getForEntity(url(path+"/limits/summary"),Map.class);
        assertThat(summary.getStatusCode()).as("%s",summary.getBody()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>)summary.getBody().get("binding")).hasSize(1);
        assertThat(summary.getBody().toString()).doesNotContain("sample-");
        for(String kind:List.of("grants","policy","rules")) {
            assertThat(raj().getForEntity(url(path+"/"+kind+"/page"),Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(operator().getForEntity(url(path+"/"+kind+"/page?size=101"),Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        var created=operator().postForEntity(url(path+"/policy"),Map.of("subject_kind","SCOPE","key","allowed_models","value",List.of("gpt-4o-mini")),Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var policies=operator().getForObject(url(path+"/policy/page"),Map.class);
        assertThat((List<?>)policies.get("items")).hasSize(1);
        assertThat(((Map)((List)policies.get("items")).getFirst())).doesNotContainKey("value");
        String policy=created.getBody().get("id").toString();
        assertThat(operator().getForObject(url(path+"/policy/entry/"+policy),Map.class).get("value")).isEqualTo(List.of("gpt-4o-mini"));
        assertThat(raj().getForEntity(url(path+"/policy/entry/"+policy),Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var grants=operator().getForEntity(url("/admin/scopes/"+root+"/grants/page?size=1"),Map.class);
        assertThat(grants.getStatusCode()).as("%s",grants.getBody()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>)grants.getBody().get("items")).hasSize(1);
    }

    private int rule(String scopeId, String budget) {
        return operator().postForEntity(url("/admin/scopes/" + scopeId + "/rules"),
                ruleBody(budget), Map.class).getStatusCode().value();
    }

    private Map<String, Object> perPrincipalBody(String budget) {
        return Map.of("amount", "cost", "budget", new java.math.BigDecimal(budget), "action", "block",
                "count_by", List.of("principal"),
                "window", Map.of("kind", "calendar", "count", 1, "unit", "month",
                        "anchor_zone", "UTC", "anchor_reset_time", "00:00", "anchor_day", 1));
    }

    private Map<String, Object> ruleBody(String budget) {
        return Map.of("amount", "cost", "budget", new java.math.BigDecimal(budget), "action", "block",
                "window", Map.of("kind", "calendar", "count", 1, "unit", "month",
                        "anchor_zone", "UTC", "anchor_reset_time", "00:00", "anchor_day", 1));
    }
}
