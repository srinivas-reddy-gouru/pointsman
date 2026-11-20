package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.ApiKeyRepository;
import dev.pointsman.gateway.identity.KeyKind;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V34 door pins — a credential says whose it is. Named mutations, each proven RED then restored:
 *
 * <ul>
 *   <li><b>M-BODY-OWNER</b>: an {@code owner_account_id} in a creation body is IGNORED and the
 *       session's account is recorded instead. Mutation: wire the body's owner into the spec →
 *       the created key's owner is the body's UUID, not the session's → red. A client-suppliable
 *       owner is a door to minting a key owned by whoever you would like to outlive you.</li>
 *   <li><b>M-DEFAULT-SERVICE</b>: an absent kind is refused 400 at every door, with a message
 *       naming BOTH kinds. Mutation: default an absent kind to service → the create succeeds →
 *       red. A hidden default is how the hole quietly persists for new keys.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=key-kind")
@ActiveProfiles("test")
class KeyKindApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired ApiKeyRepository apiKeys;
    @Autowired PasswordEncoder passwordEncoder;

    private UUID adminAccountId;
    private UUID orgId;
    private UUID userId;

    @BeforeEach
    void seed() {
        apiKeys.deleteAll();
        accounts.deleteAll();
        adminAccountId = accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN)).getId();
        orgId = create("/admin/organizations", Map.of("name", "Kind Co"));
        UUID appId = create("/admin/organizations/" + orgId + "/apps", Map.of("name", "app"));
        userId = create("/admin/apps/" + appId + "/users", Map.of("email", "kind@co.dev"));
    }

    // ── the kind refusal, at more than one door ─────────────────────────────────

    @Test
    void absentKindIsRefusedAtTheOrgDoorNamingBothKinds() {
        ResponseEntity<Map> resp = post("/admin/organizations/" + orgId + "/keys", Map.of("label", "k"));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getBody().toString()).contains("personal").contains("service");
    }

    @Test
    void absentKindIsRefusedAtTheUserDoorToo_andAnEmptyBodyIsTheSameRefusal() {
        assertThat(post("/admin/users/" + userId + "/keys", Map.of("label", "k")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/admin/organizations/" + orgId + "/keys", Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void unclassifiedCannotBeDeclared() {
        ResponseEntity<Map> resp = post("/admin/organizations/" + orgId + "/keys",
                Map.of("label", "k", "kind", "unclassified"));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getBody().toString()).contains("nobody was asked");
    }

    // ── the session-capture pin (M-BODY-OWNER) ──────────────────────────────────

    @Test
    void personalKeyRecordsTheSessionsAccount_neverTheBodys() {
        UUID bodysChoice = UUID.randomUUID();
        ResponseEntity<Map> resp = post("/admin/organizations/" + orgId + "/keys",
                Map.of("label", "mine", "kind", "personal", "owner_account_id", bodysChoice.toString()));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ApiKey created = apiKeys.findById(UUID.fromString((String) resp.getBody().get("id"))).orElseThrow();
        assertThat(created.getKind()).isEqualTo(KeyKind.PERSONAL);
        assertThat(created.getOwnerAccountId())
                .as("the owner is the SESSION's account - a body-supplied owner is ignored")
                .isEqualTo(adminAccountId)
                .isNotEqualTo(bodysChoice);
    }

    @Test
    void serviceKeyRecordsNoOwner_evenWhenTheCreatorIsLoggedIn() {
        ResponseEntity<Map> resp = post("/admin/organizations/" + orgId + "/keys",
                Map.of("label", "integration", "kind", "service"));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ApiKey created = apiKeys.findById(UUID.fromString((String) resp.getBody().get("id"))).orElseThrow();
        assertThat(created.getKind()).isEqualTo(KeyKind.SERVICE);
        assertThat(created.getOwnerAccountId()).isNull();
    }

    // ── classification: settle-once through the door ────────────────────────────

    @Test
    void unclassifiedSettlesToPersonalByNamingARealOwner_thenIsImmutable() {
        UUID keyId = seedUnclassifiedKey();

        // resolving to personal without naming an owner is refused
        assertThat(putKind(keyId, Map.of("kind", "personal")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        // naming an account that does not exist is refused (the column is a flat pointer, so the
        // door is where existence is checked)
        assertThat(putKind(keyId, Map.of("kind", "personal", "owner_account_id", UUID.randomUUID().toString()))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<Map> settled = putKind(keyId,
                Map.of("kind", "personal", "owner_account_id", adminAccountId.toString()));
        assertThat(settled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(apiKeys.findById(keyId).orElseThrow().getOwnerAccountId()).isEqualTo(adminAccountId);

        // …and once settled, settled: the 409 steers to reissue
        ResponseEntity<Map> again = putKind(keyId, Map.of("kind", "service"));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody().toString()).contains("reissue");
    }

    @Test
    void unclassifiedSettlesToServiceNamingNobody() {
        UUID keyId = seedUnclassifiedKey();
        assertThat(putKind(keyId, Map.of("kind", "service", "owner_account_id", adminAccountId.toString()))
                .getStatusCode())
                .as("a service key has no owner - naming one is a contradiction, not a suggestion")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(putKind(keyId, Map.of("kind", "service")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(apiKeys.findById(keyId).orElseThrow().getKind()).isEqualTo(KeyKind.SERVICE);
    }

    @Test
    void aDeclaredKeyRefusesReclassificationWithTheReissueSteer() {
        ResponseEntity<Map> resp = post("/admin/organizations/" + orgId + "/keys",
                Map.of("label", "declared", "kind", "service"));
        UUID keyId = UUID.fromString((String) resp.getBody().get("id"));

        ResponseEntity<Map> refused = putKind(keyId,
                Map.of("kind", "personal", "owner_account_id", adminAccountId.toString()));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refused.getBody().toString()).contains("reissue");
    }

    // ── V34 surface: the list says whose (the ruling's promised surface reads truthfully) ──

    @Test
    @SuppressWarnings("unchecked")
    void theListCarriesKindAndWhose_andUnclassifiedIsNeverShownAsService() {
        post("/admin/organizations/" + orgId + "/keys", Map.of("label", "mine", "kind", "personal"));
        post("/admin/organizations/" + orgId + "/keys", Map.of("label", "integration", "kind", "service"));
        seedUnclassifiedKey();

        ResponseEntity<Map> resp = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/organizations/" + orgId + "/keys?size=100"), Map.class);
        java.util.List<Map<String, Object>> items =
                (java.util.List<Map<String, Object>>) resp.getBody().get("items");
        Map<String, Object> personal = items.stream().filter(k -> "mine".equals(k.get("label"))).findFirst().orElseThrow();
        Map<String, Object> service = items.stream().filter(k -> "integration".equals(k.get("label"))).findFirst().orElseThrow();
        Map<String, Object> unclassified = items.stream().filter(k -> "UNCLASSIFIED".equals(k.get("kind"))).findFirst().orElseThrow();

        assertThat(personal.get("kind")).isEqualTo("PERSONAL");
        assertThat(personal.get("owner_username"))
                .as("a personal key shows WHOSE it is - the batch-resolved username, not a bare UUID")
                .isEqualTo("admin");
        assertThat(service.get("kind")).isEqualTo("SERVICE");
        assertThat(service.get("owner_username")).isNull();
        // the ruling's whole point: the honest nobody-was-asked record travels AS ITSELF
        assertThat(unclassified.get("kind")).isEqualTo("UNCLASSIFIED");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    /** Pre-V34 keys exist only via the migration's stamp; tests seed the same state directly. */
    private UUID seedUnclassifiedKey() {
        ApiKey key = new ApiKey("hash-" + UUID.randomUUID(), "pointsman_test_00000000", KeyKind.UNCLASSIFIED, null);
        key.setOrgId(orgId);
        return apiKeys.save(key).getId();
    }

    private ResponseEntity<Map> post(String path, Map<String, Object> body) {
        return rest.withBasicAuth("admin", "pw").postForEntity(url(path), body, Map.class);
    }

    private ResponseEntity<Map> putKind(UUID keyId, Map<String, Object> body) {
        return rest.withBasicAuth("admin", "pw").exchange(url("/admin/keys/" + keyId + "/kind"),
                HttpMethod.PUT, new HttpEntity<>(body), Map.class);
    }

    private UUID create(String path, Map<String, Object> body) {
        return UUID.fromString((String) post(path, body).getBody().get("id"));
    }

    private String url(String p) {
        return "http://localhost:" + port + p;
    }
}
