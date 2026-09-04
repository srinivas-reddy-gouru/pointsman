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
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arc B: the policy write door and the composed preview. Same fixture as ScopeTreeApiTest -
 * the dual-write listener projects the operator to OWNER at the root, and everything below
 * happens through the endpoints under test.
 *
 * <p>What is pinned here, by name:
 * <ul>
 *   <li>M-POLICY-DOOR-ID-SPACE-UNGUARDED: a PRINCIPAL subject id with no principals row, and
 *       a CREDENTIAL subject id with no api_keys row, are refused naming the missing home
 *       table - the write-door half of the one-id-space pin.</li>
 *   <li>M-POLICY-CLAMP-SKIPS-ANCESTOR: entries the composed ancestor policy excludes are
 *       refused naming the exclusion - under INTERSECT they would be stored and never
 *       effective.</li>
 *   <li>M-POLICY-PREVIEW-DROPS-LEVEL: the preview composes EVERY level on the path, not just
 *       the target's rows - dropping an ancestor widens the answer.</li>
 *   <li>The preview says on the wire that the request path does not read it yet
 *       (enforced_on_request_path=false) - a preview that can be right while the live path
 *       does something else must say so where machines can see it.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class ScopePolicyApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired ApiKeyRepository keys;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired dev.pointsman.gateway.core.store.CoreStore core;

    @BeforeEach
    void seed() {
        jdbc.update("delete from policy_value");
        keys.deleteAll();
        accounts.deleteAll();
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        int removed;
        do {
            removed = jdbc.update("delete from scopes where id not in "
                    + "(select parent_id from scopes where parent_id is not null)");
        } while (removed > 0);
        accounts.save(new AdminAccount("operator", passwordEncoder.encode("op-pw"), Role.ADMIN));
        accounts.save(new AdminAccount("raj", passwordEncoder.encode("raj-pw"), Role.VIEWER));
    }

    @Test
    void aMisspelledAllowPolicyIsRefusedNotCoercedToInherit() {
        // Until 2026-09-04 "EXPLICT" became INHERIT silently: the caller asked for the restrictive
        // policy and got the permissive one, and the V11 CHECK could never fire because the code
        // normalised first. Against an unknown id the vocabulary is refused BEFORE the lookup
        // (400), while a legal value against the same unknown id still reaches the lookup (404):
        // that pair is what proves the 400 is the vocabulary, not the id.
        String missing = java.util.UUID.randomUUID().toString();
        var headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        var typo = operator().exchange(url("/admin/allow-policy/org/" + missing), org.springframework.http.HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>("{\"allow_policy\":\"EXPLICT\",\"allowed_models\":[\"m\"]}", headers), String.class);
        assertThat(typo.getStatusCode().value()).as("a misspelled policy is a 400, never a silent INHERIT").isEqualTo(400);
        assertThat(typo.getBody()).contains("allow_policy");
        var legal = operator().exchange(url("/admin/allow-policy/org/" + missing), org.springframework.http.HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>("{\"allow_policy\":\"inherit\"}", headers), String.class);
        assertThat(legal.getStatusCode().value()).as("the legal word reaches the lookup, which refuses the id").isEqualTo(404);
    }

    private TestRestTemplate operator() { return rest.withBasicAuth("operator", "op-pw"); }
    private TestRestTemplate raj()      { return rest.withBasicAuth("raj", "raj-pw"); }

    private String url(String path) { return "http://localhost:" + port + path; }

    private String rootId() {
        ResponseEntity<Map> root = operator().getForEntity(url("/admin/scopes/root"), Map.class);
        assertThat(root.getStatusCode().value()).isEqualTo(200);
        return (String) root.getBody().get("id");
    }

    private String scope(String parentId, String name, String slug) {
        ResponseEntity<Map> res = operator().postForEntity(url("/admin/scopes"),
                Map.of("parent_id", parentId, "name", name, "slug", slug), Map.class);
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(201);
        return (String) res.getBody().get("id");
    }

    private ResponseEntity<Map> put(String scopeId, Map<String, Object> body) {
        return operator().postForEntity(url("/admin/scopes/" + scopeId + "/policy"), body, Map.class);
    }

    private static Map<String, Object> scopePolicy(String... models) {
        return Map.of("subject_kind", "SCOPE", "key", "allowed_models", "value", List.of(models));
    }

    @Test
    @DisplayName("the door: closed vocabularies, subject shapes, duplicates - refused by name")
    void theDoorRefusesByName() {
        String root = rootId();
        String tenant = scope(root, "Apple", "apple");

        ResponseEntity<Map> unknownKey = put(tenant, Map.of("subject_kind", "SCOPE",
                "key", "allowed_regions", "value", List.of("eu")));
        assertThat(unknownKey.getStatusCode().value()).isEqualTo(400);
        assertThat(unknownKey.getBody().toString()).contains("policy key vocabulary");

        ResponseEntity<Map> empty = put(tenant, Map.of("subject_kind", "SCOPE",
                "key", "allowed_models", "value", List.of()));
        assertThat(empty.getStatusCode().value()).isEqualTo(400);
        assertThat(empty.getBody().toString()).contains("non-empty");

        ResponseEntity<Map> scopeWithSubject = put(tenant, Map.of("subject_kind", "SCOPE",
                "subject_id", UUID.randomUUID().toString(),
                "key", "allowed_models", "value", List.of("gpt-4o")));
        assertThat(scopeWithSubject.getStatusCode().value()).isEqualTo(400);
        assertThat(scopeWithSubject.getBody().toString()).contains("names nobody");

        assertThat(put(tenant, scopePolicy("gpt-4o", "llama3")).getStatusCode().value()).isEqualTo(201);
        ResponseEntity<Map> duplicate = put(tenant, scopePolicy("gpt-4o"));
        assertThat(duplicate.getStatusCode().value()).as("body: %s", duplicate.getBody()).isEqualTo(409);
        assertThat(duplicate.getBody().toString()).contains("delete-then-create");
    }

    @Test
    @DisplayName("M-POLICY-DOOR-ID-SPACE-UNGUARDED: subject ids must have a home row, named")
    void theIdSpaceIsGuardedAtTheDoor() {
        String root = rootId();
        String tenant = scope(root, "Apple", "apple");

        // An orphan PRINCIPAL id: refused naming principals.
        ResponseEntity<Map> orphanPrincipal = put(tenant, Map.of("subject_kind", "PRINCIPAL",
                "subject_id", UUID.randomUUID().toString(),
                "key", "allowed_models", "value", List.of("gpt-4o")));
        assertThat(orphanPrincipal.getStatusCode().value()).isEqualTo(400);
        assertThat(orphanPrincipal.getBody().toString()).contains("not a principals row");

        // An orphan CREDENTIAL id: refused naming api_keys.
        ResponseEntity<Map> orphanCredential = put(tenant, Map.of("subject_kind", "CREDENTIAL",
                "subject_id", UUID.randomUUID().toString(),
                "key", "allowed_models", "value", List.of("gpt-4o")));
        assertThat(orphanCredential.getStatusCode().value()).isEqualTo(400);
        assertThat(orphanCredential.getBody().toString()).contains("not an api_keys row");

        // A REAL principal in the tenant: accepted.
        var sarah = core.createPrincipal(dev.pointsman.gateway.core.principal.PrincipalRef.Kind.HUMAN,
                UUID.fromString(tenant), "Sarah", null, java.time.Instant.now());
        ResponseEntity<Map> realPrincipal = put(tenant, Map.of("subject_kind", "PRINCIPAL",
                "subject_id", sarah.id().toString(),
                "key", "allowed_models", "value", List.of("gpt-4o")));
        assertThat(realPrincipal.getStatusCode().value())
                .as("body: %s", realPrincipal.getBody()).isEqualTo(201);

        // A REAL credential: accepted. Minimal row, straight into the table - the door checks
        // existence, not shape.
        UUID keyId = UUID.randomUUID();
        jdbc.update("insert into api_keys (id, key_hash, kind, allow_policy, status, created_at) "
                + "values (?, ?, 'UNCLASSIFIED', 'INHERIT', 'ACTIVE', now())",
                keyId, "test-hash-" + keyId);
        ResponseEntity<Map> realCredential = put(tenant, Map.of("subject_kind", "CREDENTIAL",
                "subject_id", keyId.toString(),
                "key", "allowed_models", "value", List.of("gpt-4o")));
        assertThat(realCredential.getStatusCode().value())
                .as("body: %s", realCredential.getBody()).isEqualTo(201);
    }

    @Test
    @DisplayName("M-POLICY-CLAMP-SKIPS-ANCESTOR: inert entries are refused naming the exclusion")
    void theClampRefusesInertEntries() {
        String root = rootId();
        String tenant = scope(root, "Apple", "apple");
        String team = scope(tenant, "Health", "health");

        assertThat(put(tenant, scopePolicy("gpt-4o", "claude-sonnet-4")).getStatusCode().value())
                .isEqualTo(201);

        // llama3 is outside the tenant's set: stored, it would never be effective - refused.
        ResponseEntity<Map> inert = put(team, scopePolicy("gpt-4o", "llama3"));
        assertThat(inert.getStatusCode().value()).as("body: %s", inert.getBody()).isEqualTo(400);
        assertThat(inert.getBody().toString()).contains("never effective");
        assertThat(inert.getBody().toString()).contains("llama3");

        // A subset writes fine.
        assertThat(put(team, scopePolicy("gpt-4o")).getStatusCode().value()).isEqualTo(201);

        // And a subject row is clamped against the FULL path including the target's own
        // SCOPE row: claude is in the tenant's set but not the team's.
        var sarah = core.createPrincipal(dev.pointsman.gateway.core.principal.PrincipalRef.Kind.HUMAN,
                UUID.fromString(tenant), "Sarah", null, java.time.Instant.now());
        ResponseEntity<Map> subjectInert = put(team, Map.of("subject_kind", "PRINCIPAL",
                "subject_id", sarah.id().toString(),
                "key", "allowed_models", "value", List.of("claude-sonnet-4")));
        assertThat(subjectInert.getStatusCode().value()).isEqualTo(400);
        assertThat(subjectInert.getBody().toString()).contains("claude-sonnet-4");
    }

    @Test
    @DisplayName("M-POLICY-PREVIEW-DROPS-LEVEL: the preview composes every level, says who bound")
    @SuppressWarnings("unchecked")
    void thePreviewComposesTheWholePath() {
        String root = rootId();
        String tenant = scope(root, "Apple", "apple");
        String team = scope(tenant, "Health", "health");
        String project = scope(team, "Summarizer", "summarizer");

        assertThat(put(tenant, scopePolicy("gpt-4o", "claude-sonnet-4", "llama3"))
                .getStatusCode().value()).isEqualTo(201);
        assertThat(put(team, scopePolicy("gpt-4o", "claude-sonnet-4"))
                .getStatusCode().value()).isEqualTo(201);

        // Preview at the PROJECT (which has no row of its own): both ancestors compose.
        ResponseEntity<Map> res = operator().getForEntity(
                url("/admin/scopes/" + project + "/policy/preview"), Map.class);
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        Map<String, Object> body = res.getBody();

        assertThat((List<String>) body.get("value"))
                .containsExactlyInAnyOrder("gpt-4o", "claude-sonnet-4");
        assertThat(body.get("unrestricted")).isEqualTo(false);
        assertThat(body.get("conflict_empty")).isEqualTo(false);

        List<Map<String, Object>> levels = (List<Map<String, Object>>) body.get("levels");
        assertThat(levels).hasSize(2);
        assertThat(levels.get(0).get("name")).isEqualTo("Apple");
        assertThat(levels.get(0).get("binding")).isEqualTo(false);   // first speaker seeds
        assertThat(levels.get(1).get("name")).isEqualTo("Health");
        assertThat(levels.get(1).get("binding")).isEqualTo(true);
        assertThat((List<String>) levels.get(1).get("removed")).containsExactly("llama3");

        // The wire says the request path does not read this yet - the preview's honesty is
        // machine-readable, not a documentation footnote.
        assertThat(body.get("enforced_on_request_path")).isEqualTo(false);

        // An empty path composes to unrestricted, absent value.
        String lone = scope(root, "Banana", "banana");
        ResponseEntity<Map> silent = operator().getForEntity(
                url("/admin/scopes/" + lone + "/policy/preview"), Map.class);
        assertThat(silent.getBody().get("unrestricted")).isEqualTo(true);
        assertThat(silent.getBody().get("value")).isNull();

        // Reading is gated natively: a principal holding nothing is refused.
        ResponseEntity<Map> gated = raj().getForEntity(
                url("/admin/scopes/" + project + "/policy/preview"), Map.class);
        assertThat(gated.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("a subject row folds into the composition after the scope rows")
    @SuppressWarnings("unchecked")
    void subjectRowsCompose() {
        String root = rootId();
        String tenant = scope(root, "Apple", "apple");
        var sarah = core.createPrincipal(dev.pointsman.gateway.core.principal.PrincipalRef.Kind.HUMAN,
                UUID.fromString(tenant), "Sarah", null, java.time.Instant.now());

        assertThat(put(tenant, scopePolicy("gpt-4o", "claude-sonnet-4")).getStatusCode().value())
                .isEqualTo(201);
        assertThat(put(tenant, Map.of("subject_kind", "PRINCIPAL",
                "subject_id", sarah.id().toString(),
                "key", "allowed_models", "value", List.of("gpt-4o")))
                .getStatusCode().value()).isEqualTo(201);

        ResponseEntity<Map> res = operator().getForEntity(
                url("/admin/scopes/" + tenant + "/policy/preview?subject_kind=PRINCIPAL&subject_id="
                        + sarah.id()), Map.class);
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat((List<String>) res.getBody().get("value")).containsExactly("gpt-4o");
        List<Map<String, Object>> levels = (List<Map<String, Object>>) res.getBody().get("levels");
        assertThat(levels).hasSize(2);
        assertThat(levels.get(1).get("subject_kind")).isEqualTo("PRINCIPAL");
        assertThat(levels.get(1).get("binding")).isEqualTo(true);

        // delete-then-create is the edit path, and delete verifies scope ownership
        String policyId = (String) ((List<Map<String, Object>>) operator()
                .getForEntity(url("/admin/scopes/" + tenant + "/policy"), List.class)
                .getBody()).get(0).get("id");
        assertThat(operator().exchange(url("/admin/scopes/" + tenant + "/policy/" + policyId),
                org.springframework.http.HttpMethod.DELETE, null, Map.class)
                .getStatusCode().value()).isEqualTo(204);
    }
}
