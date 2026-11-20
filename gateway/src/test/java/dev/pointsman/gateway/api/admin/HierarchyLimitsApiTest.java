package dev.pointsman.gateway.api.admin;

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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slice 2a — the restrict-only limit clamp + per-node effective read. Pins:
 * <ul>
 *   <li><b>M-CLAMP-CHILD-LE-PARENT</b>: a node's positive limit may not be SET above its parent effective
 *       ceiling — the update AND the create paths reject with 400. Mutation: drop the clamp call → the
 *       write succeeds (200) → red.</li>
 *   <li><b>M-CLAMP-EFFECTIVE-NOT-SET</b>: the ceiling is the parent's <b>effective</b> value (chain-walked),
 *       not its raw immediate-parent set value — org=$100, app=inherit, user=$500 is rejected and names the
 *       ORG. Mutation: resolve only the immediate parent's set value (the inheriting app has no cap) → the
 *       user write succeeds → red.</li>
 *   <li><b>M-CROSS-ORG-ISOLATION</b>: a TENANT_ADMIN cannot PUT limits on a foreign org's app / user / key
 *       (404-as-missing). Mutation: drop a gate → the cross-org write succeeds → red.</li>
 * </ul>
 * The effective read reports set / ceiling / effective (min-wins) with the binding ancestor.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=hierarchy-limits")
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class HierarchyLimitsApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;

    private UUID orgA, orgB, appA, appB, userA, userB, keyB;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        orgA = createOrg("Alpha"); orgB = createOrg("Beta");
        accounts.save(new AdminAccount("tenantA", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgA));
        appA = createApp(orgA, "A-app"); appB = createApp(orgB, "B-app");
        userA = createUser(appA, "a@alpha.dev"); userB = createUser(appB, "b@beta.dev");
        keyB = issueKeyUnderUser(userB);
        // The operator sets orgA's budget ceiling to $100 (ADMIN-only, the tenant's envelope).
        assertThat(putLimits("admin", "/admin/organizations/" + orgA + "/limits", Map.of("max_budget", 100)))
                .isEqualTo(HttpStatus.OK);
    }

    // ── M-CLAMP-CHILD-LE-PARENT ────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void rulePagesKeepCompleteBindingReferencesAndScopedCounts() {
        var parent=postRule("/admin/organizations/"+orgA+"/rules",perPersonMonthly(1000));
        assertThat(parent.getStatusCode().value()).isEqualTo(201);
        var local=postRule("/admin/apps/"+appA+"/rules",perPersonMonthly(300));
        assertThat(local.getStatusCode().value()).isEqualTo(201);
        Map body=rest.withBasicAuth("admin","pw").getForObject(url("/admin/apps/"+appA+"/rules/page?size=1"),Map.class);
        assertThat((List<?>)body.get("items")).hasSize(1);
        assertThat(((Number)body.get("total")).intValue()).isGreaterThanOrEqualTo(2);
        assertThat((List<?>)body.get("references")).isNotEmpty();
        assertThat(rest.withBasicAuth("tenantA","pw").getForEntity(url("/admin/apps/"+appB+"/rules/page"),Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.withBasicAuth("admin","pw").getForEntity(url("/admin/apps/"+appA+"/rules/page?size=101"),Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("M-CLAMP-CHILD-LE-PARENT: a child limit above the parent ceiling is a 400 on update AND create")
    void childAboveParentIsRejected() {
        // update: user budget $500 > org $100 → 400; $50 (within) → 200
        assertThat(putLimits("admin", "/admin/users/" + userA + "/limits", Map.of("max_budget", 500)))
                .as("user above org ceiling").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(putLimits("admin", "/admin/users/" + userA + "/limits", Map.of("max_budget", 50)))
                .as("user within ceiling").isEqualTo(HttpStatus.OK);
        // create path: a new app with budget $500 under org $100 → 400 (the create paths clamp too)
        assertThat(rest.withBasicAuth("admin", "pw").postForEntity(
                        url("/admin/organizations/" + orgA + "/apps"), Map.of("name", "big", "max_budget", 500), Map.class)
                .getStatusCode()).as("create app above org ceiling").isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── M-CLAMP-EFFECTIVE-NOT-SET ───────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-CLAMP-EFFECTIVE-NOT-SET: the ceiling is the chain-walked effective value, not the immediate parent's set value")
    void ceilingIsTheEffectiveParentNotTheRawSet() {
        // appA sets NO budget (inherit). A user under it proposing $500 must still be rejected — the walk
        // passes the inheriting app and binds on the org's $100. And the error must name the ORG.
        var resp = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/users/" + userA + "/limits"),
                org.springframework.http.HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>(Map.of("max_budget", 500)), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> error = (Map<String, Object>) resp.getBody().get("error");
        assertThat((String) error.get("message")).as("names the binding ancestor").contains("org").contains("$100");
    }

    // ── M-CROSS-ORG-ISOLATION (per endpoint) ─────────────────────────────────────────

    @Test
    @DisplayName("M-CROSS-ORG-ISOLATION: a TENANT_ADMIN cannot set limits on a foreign org's app / user / key")
    void tenantCannotWriteForeignLimits() {
        // own app — allowed (within org ceiling, empty body)
        assertThat(putLimits("tenantA", "/admin/apps/" + appA + "/limits", Map.of())).isEqualTo(HttpStatus.OK);
        // foreign app / user / key — 404-as-missing
        assertThat(putLimits("tenantA", "/admin/apps/" + appB + "/limits", Map.of("max_budget", 10)))
                .as("foreign app").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(putLimits("tenantA", "/admin/users/" + userB + "/limits", Map.of("max_budget", 10)))
                .as("foreign user").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(putLimits("tenantA", "/admin/keys/" + keyB + "/limits", Map.of("max_budget", 10)))
                .as("foreign key").isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── key model resolution and the tenant default (16 Oct 2026) ─────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-TENANT-KEY-POLICY: a TENANT_ADMIN sets its own keys' resolution; a foreign key 404s; the read names each source")
    void tenantAdminSetsOwnKeyResolutionAndTheReadNamesSources() {
        UUID keyA = issueKeyUnderUser(userA);
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("omitted_model", "refuse");
        body.put("fallback_mode", "consistency");
        assertThat(putLimits("tenantA", "/admin/keys/" + keyA + "/policy", body)).isEqualTo(HttpStatus.OK);
        assertThat(putLimits("tenantA", "/admin/keys/" + keyB + "/policy", body))
                .as("foreign key: 404-as-missing, like its limits").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(putLimits("tenantA", "/admin/organizations/" + orgA + "/default-model",
                Map.of("default_model", "tenant-model"))).isEqualTo(HttpStatus.OK);

        Map<String, Object> r = get("tenantA", "/admin/keys/" + keyA + "/resolution");
        assertThat((Map<String, Object>) r.get("omitted_model"))
                .containsEntry("stored", "refuse").containsEntry("effective", "refuse").containsEntry("source", "key");
        assertThat((Map<String, Object>) r.get("default_model"))
                .containsEntry("effective", "tenant-model").containsEntry("source", "tenant");
        assertThat((Map<String, Object>) r.get("unknown_model")).containsEntry("source", "gateway");
        assertThat(r.get("fallback_mode")).isEqualTo("consistency");
        assertThat(r.get("tenant_default_model")).isEqualTo("tenant-model");
        assertThat(rest.withBasicAuth("tenantA", "pw").getForEntity(url("/admin/keys/" + keyB + "/resolution"), Map.class)
                .getStatusCode()).as("a foreign key's resolution is not readable").isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("the tenant default's reach counts the org's active keys: inheriting, own default, refusing")
    void tenantDefaultReach() {
        UUID inherits = issueKeyUnderUser(userA);
        UUID own = issueKeyUnderUser(userA);
        assertThat(putLimits("admin", "/admin/keys/" + own + "/policy", Map.of("default_model", "key-model")))
                .isEqualTo(HttpStatus.OK);
        assertThat(putLimits("admin", "/admin/keys/" + inherits + "/policy", Map.of("omitted_model", "refuse")))
                .isEqualTo(HttpStatus.OK);
        Map<String, Object> r = get("tenantA", "/admin/organizations/" + orgA + "/default-model");
        assertThat(((Number) r.get("keys_active")).intValue()).isEqualTo(2);
        assertThat(((Number) r.get("keys_inheriting")).intValue()).isEqualTo(1);
        assertThat(((Number) r.get("keys_own_default")).intValue()).isEqualTo(1);
        assertThat(((Number) r.get("keys_refusing")).intValue()).isEqualTo(1);
        assertThat(r.get("default_model")).isNull();
        assertThat(r.get("known")).as("no default: nothing to judge").isNull();
        assertThat(r.get("gateway_omitted_model")).isEqualTo("route");
        assertThat(putLimits("tenantA", "/admin/organizations/" + orgB + "/default-model",
                Map.of("default_model", "x"))).as("a foreign tenant's default").isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── the effective read ───────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the effective read reports set / ceiling / effective (min-wins) with the binding ancestor")
    void effectiveReadResolvesTheChain() {
        // userA sets no budget yet → inherits the org's $100 ceiling as its effective
        Map<String, Object> before = get("admin", "/admin/users/" + userA + "/effective-limits");
        Map<String, Object> b0 = (Map<String, Object>) before.get("budget_usd");
        assertThat(b0.get("set")).as("no own cap").isNull();
        assertThat(((Number) b0.get("ceiling")).intValue()).isEqualTo(100);
        assertThat(((Number) b0.get("effective")).intValue()).as("inherits the org ceiling").isEqualTo(100);
        assertThat(b0.get("ceiling_source")).isEqualTo("org");

        // set userA budget $50 (< $100) → set=50, effective=50 (its own, tighter), ceiling still 100
        assertThat(putLimits("admin", "/admin/users/" + userA + "/limits", Map.of("max_budget", 50))).isEqualTo(HttpStatus.OK);
        Map<String, Object> after = get("admin", "/admin/users/" + userA + "/effective-limits");
        Map<String, Object> b1 = (Map<String, Object>) after.get("budget_usd");
        assertThat(((Number) b1.get("set")).intValue()).isEqualTo(50);
        assertThat(((Number) b1.get("effective")).intValue()).isEqualTo(50);
        assertThat(((Number) b1.get("ceiling")).intValue()).isEqualTo(100);
        // THE DIALOG'S WINDOW BADGE READS THIS: the scope's own budget rule's window - monthly
        // by the writer's default, never the engine-global setting (a monthly budget must not
        // render as daily)
        assertThat(after.get("budget_window")).isEqualTo("MONTHLY");
    }

    // ── THE RULES' DOOR (list / create / delete per scope) ───────────────────────────

    /** The recurring wire shape: a per-person monthly budget - count_by [principal], cost,
     *  calendar month, block. Shape-equal across calls, so conflict and composure both fire. */
    private static Map<String, Object> perPersonMonthly(Object budget) {
        return Map.of(
                "count_by", java.util.List.of("principal"),
                "amount", "cost",
                "budget", budget,
                "window", Map.of("kind", "calendar", "count", 1, "unit", "month",
                        "anchor_zone", "UTC", "anchor_reset_time", "00:00", "anchor_day", 1),
                "action", "block");
    }

    @SuppressWarnings("unchecked")
    private org.springframework.http.ResponseEntity<Map> postRule(String path, Map<String, Object> body) {
        return rest.withBasicAuth("admin", "pw").postForEntity(url(path), body, Map.class);
    }

    @SuppressWarnings("unchecked")
    private static String errorMessage(Map body) {
        return (String) ((Map<String, Object>) body.get("error")).get("message");
    }

    @Test
    @DisplayName("DOOR: a rolling cost rule is a REFUSAL, not a success - a budget meters a calendar period, and the row would be stored and never tracked")
    void doorRefusesARollingCostRule() {
        var refused = postRule("/admin/organizations/" + orgA + "/rules", Map.of(
                "count_by", java.util.List.of(),
                "amount", "cost",
                "budget", 100,
                "window", Map.of("kind", "rolling", "count", 1, "unit", "minute"),
                "action", "block"));
        assertThat(refused.getStatusCode())
                .as("the drop-the-refusal mutation must redden this")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorMessage(refused.getBody()))
                .as("the message explains rather than only forbids")
                .contains("meters a calendar period").contains("never tracked");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("DOOR: a same-shape create is a CONFLICT naming the existing rule - same-shape rules compose, and a second row would be a second number nobody knows about")
    void doorSameShapeCreateIsAConflictNamingTheExistingRule() {
        var first = postRule("/admin/organizations/" + orgA + "/rules", perPersonMonthly(100));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String firstId = (String) first.getBody().get("id");

        var second = postRule("/admin/organizations/" + orgA + "/rules", perPersonMonthly(500));
        assertThat(second.getStatusCode())
                .as("the allow-duplicate mutation must redden this").isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorMessage(second.getBody()))
                .as("names the existing rule so a client can steer the user to it")
                .contains(firstId);
    }

    @Test
    @DisplayName("DOOR: a value looser than a composable ancestor's is refused, naming the ancestor and its number - the honesty half, since the tighter parent would always bind")
    void doorRefusesAValueLooserThanAnAncestors() {
        assertThat(postRule("/admin/organizations/" + orgA + "/rules", perPersonMonthly(100))
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);

        var loose = postRule("/admin/apps/" + appA + "/rules", perPersonMonthly(500));
        assertThat(loose.getStatusCode())
                .as("the dropped-refusal mutation must redden this").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorMessage(loose.getBody()))
                .as("names the ancestor and the number").contains("org").contains("100");

        assertThat(postRule("/admin/apps/" + appA + "/rules", perPersonMonthly(50))
                .getStatusCode()).as("a tighter value is welcome").isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("DOOR: deleting an inherited rule at a child scope refuses - provenance is not editable downward - and deleting a local rule works")
    void doorDeleteOfAnInheritedRuleRefuses() {
        String orgRuleId = (String) postRule("/admin/organizations/" + orgA + "/rules",
                perPersonMonthly(100)).getBody().get("id");
        String appRuleId = (String) postRule("/admin/apps/" + appA + "/rules",
                perPersonMonthly(50)).getBody().get("id");

        var refused = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/apps/" + appA + "/rules/" + orgRuleId),
                org.springframework.http.HttpMethod.DELETE, null, Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorMessage(refused.getBody())).contains("inherited").contains("org");

        assertThat(rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/apps/" + appA + "/rules/" + appRuleId),
                org.springframework.http.HttpMethod.DELETE, null, Map.class).getStatusCode())
                .as("a local rule deletes normally").isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("DOOR: list marks inherited rules with their scope and IDENTIFIES composure pairs - the server owns identity, the client never reimplements it")
    void doorListMarksInheritanceAndIdentifiesComposure() {
        String orgRuleId = (String) postRule("/admin/organizations/" + orgA + "/rules",
                perPersonMonthly(100)).getBody().get("id");
        String appRuleId = (String) postRule("/admin/apps/" + appA + "/rules",
                perPersonMonthly(50)).getBody().get("id");

        java.util.List<Map<String, Object>> rules = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/apps/" + appA + "/rules"), java.util.List.class).getBody();

        Map<String, Object> local = rules.stream()
                .filter(r -> appRuleId.equals(r.get("id"))).findFirst().orElseThrow();
        assertThat(local.get("inherited")).isEqualTo(false);
        assertThat(local.get("composes_with"))
                .as("the local rule names the BINDING composable ancestor rule")
                .isEqualTo(orgRuleId);

        Map<String, Object> inherited = rules.stream()
                .filter(r -> orgRuleId.equals(r.get("id"))).findFirst().orElseThrow();
        assertThat(inherited.get("inherited")).isEqualTo(true);
        assertThat(inherited.get("from")).as("marked with the scope it comes from").isEqualTo("org");
        assertThat(inherited.get("composes_with")).isNull();

        // the org's BOX budget (the seed's $100) is an ordinary inherited rule here - and it
        // STACKS (scope-counted), so it pairs with nothing
        Map<String, Object> boxRule = rules.stream()
                .filter(r -> Boolean.TRUE.equals(r.get("inherited")))
                .filter(r -> ((java.util.List<String>) r.get("count_by")).isEmpty())
                .findFirst().orElseThrow();
        assertThat(boxRule.get("composes_with")).isNull();
    }

    @SuppressWarnings("unchecked")
    private org.springframework.http.ResponseEntity<Map> putRule(String path, Map<String, Object> body) {
        return rest.withBasicAuth("admin", "pw").exchange(url(path),
                org.springframework.http.HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>(body), Map.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("DOOR UPDATE: the number changes in place - and a SHAPE change is refused saying why, an action change with the create-and-delete steer")
    void doorUpdateChangesTheNumberAndRefusesAShapeChange() {
        String ruleId = (String) postRule("/admin/organizations/" + orgA + "/rules",
                perPersonMonthly(100)).getBody().get("id");
        String path = "/admin/organizations/" + orgA + "/rules/" + ruleId;

        var updated = putRule(path, perPersonMonthly(80));
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) updated.getBody().get("budget")).intValue()).isEqualTo(80);

        // a count_by change is a different counter - refused, saying why. The allow-shape-change
        // mutation must redden this.
        Map<String, Object> reshaped = new java.util.HashMap<>(perPersonMonthly(80));
        reshaped.put("count_by", java.util.List.of("credential"));
        var shape = putRule(path, reshaped);
        assertThat(shape.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorMessage(shape.getBody())).contains("never the shape");

        // an action change is refused AS a shape change, with the identity ruling's steer
        Map<String, Object> reactioned = new java.util.HashMap<>(perPersonMonthly(80));
        reactioned.put("action", "warn");
        var action = putRule(path, reactioned);
        assertThat(action.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorMessage(action.getBody()))
                .as("says why: a different rule under the identity ruling")
                .contains("DIFFERENT rule").contains("create the new rule and delete this one");
    }

    @Test
    @DisplayName("DOOR UPDATE: a new number looser than a composable ancestor's is refused, naming it - the clamp carries over")
    void doorUpdateRefusesAValueLooserThanAnAncestors() {
        assertThat(postRule("/admin/organizations/" + orgA + "/rules", perPersonMonthly(100))
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String appRuleId = (String) postRule("/admin/apps/" + appA + "/rules",
                perPersonMonthly(50)).getBody().get("id");
        String path = "/admin/apps/" + appA + "/rules/" + appRuleId;

        var loose = putRule(path, perPersonMonthly(500));
        assertThat(loose.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorMessage(loose.getBody())).contains("org").contains("100");

        assertThat(putRule(path, perPersonMonthly(90)).getStatusCode())
                .as("a tighter move is welcome").isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("DOOR UPDATE: an inherited rule refuses at a child scope, as deletion does - provenance is not editable downward")
    void doorUpdateOfAnInheritedRuleRefuses() {
        String orgRuleId = (String) postRule("/admin/organizations/" + orgA + "/rules",
                perPersonMonthly(100)).getBody().get("id");

        var refused = putRule("/admin/apps/" + appA + "/rules/" + orgRuleId, perPersonMonthly(80));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorMessage(refused.getBody())).contains("inherited").contains("org");
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private HttpStatus putLimits(String user, String path, Map<String, Object> body) {
        return (HttpStatus) rest.withBasicAuth(user, "pw").exchange(url(path),
                org.springframework.http.HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>(body), Map.class).getStatusCode();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").getForEntity(url(path), Map.class).getBody();
    }

    private UUID issueKeyUnderUser(UUID userId) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/users/" + userId + "/keys"), Map.of("label", "k", "kind", "service"), Map.class).getBody().get("id"));
    }

    private UUID createOrg(String name) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/organizations"), Map.of("name", name), Map.class).getBody().get("id"));
    }

    private UUID createApp(UUID orgId, String name) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/organizations/" + orgId + "/apps"), Map.of("name", name), Map.class).getBody().get("id"));
    }

    private UUID createUser(UUID appId, String email) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/apps/" + appId + "/users"), Map.of("email", email), Map.class).getBody().get("id"));
    }

    private String url(String p) {
        return "http://localhost:" + port + p;
    }
}
