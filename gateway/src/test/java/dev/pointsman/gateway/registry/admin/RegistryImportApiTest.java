package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * C1 — THE import pipeline (docs/project/design/config-import-design.md): plan → apply, three doors, DB stays
 * the only truth. Named mutations:
 * <ul>
 *   <li><b>M-PARTIAL</b>: apply the valid rows despite an error entry → the all-or-nothing test
 *       (nothing applies) reddens.</li>
 *   <li><b>M-DIRTY-PLAN</b>: dry-run persists → the changes-nothing assertions redden.</li>
 *   <li><b>M-PLAN-LIES</b>: apply skips a field the plan diffed → plan and DB diverge → red.</li>
 *   <li><b>the round-trip pin</b>: export → import → all-unchanged; breaking a DTO mapping or a
 *       diff normalization produces phantom diffs → red.</li>
 * </ul>
 * The registry TABLES start empty in the test profile (the yaml RegistrySeed snapshot is the
 * data plane's fallback and irrelevant here — this pipeline is about rows).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=registry-import")
@ActiveProfiles("test")
class RegistryImportApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired RegistryProviderRepository providers;
    @Autowired RegistryModelRepository models;
    @Autowired RegistryVersionRepository versions;
    @Autowired RegistryImportService importService;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    /** The canonical example: 2 providers, 3 models, in-file provider + fallback references. */
    private static final String EXAMPLE_JSON = """
            {
              "providers": [
                { "name": "openai", "adapter_type": "openai", "enabled": true },
                { "name": "deepseek", "adapter_type": "openai_compatible",
                  "base_url": "https://api.deepseek.com/v1",
                  "credential_ref": "env:PATH",
                  "quirks": { "maxTokensField": "max_tokens" },
                  "timeout_ms": 60000, "enabled": true }
              ],
              "models": [
                { "provider_name": "openai", "model_id": "gpt-4o",
                  "input_per1k": 0.005, "output_per1k": 0.015,
                  "context_window": 128000, "enabled": true },
                { "provider_name": "openai", "model_id": "gpt-4o-mini",
                  "input_per1k": 0.0006, "output_per1k": 0.0024,
                  "fallback_model": "gpt-4o", "enabled": true },
                { "provider_name": "deepseek", "model_id": "deepseek-chat",
                  "input_per1k": 0.0002, "output_per1k": 0.0011,
                  "tags": ["economy"], "enabled": true }
              ]
            }
            """;

    @BeforeEach
    void clean() throws Exception {
        models.deleteAll();
        providers.deleteAll();
        // the single-row version counter (V6 seeds it in prod; the H2 context needs it seeded
        // here or bump() updates nothing and the convergence assertions read a fiction)
        if (versions.findById(1).isEmpty()) {
            var ctor = RegistryVersion.class.getDeclaredConstructor();
            ctor.setAccessible(true);
            versions.save(ctor.newInstance());
        }
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        users.save(new AdminAccount("viewer", passwordEncoder.encode("pw"), Role.VIEWER));
    }

    // ── M-DIRTY-PLAN's target ─────────────────────────────────────────────────

    @Test
    @DisplayName("dry_run=true returns the full PLAN and changes NOTHING (M-DIRTY-PLAN's target)")
    void dryRunChangesNothing() {
        long versionBefore = versions.currentVersion().orElse(0L);

        Map<String, Object> body = post("/admin/registry/import?dry_run=true", EXAMPLE_JSON,
                MediaType.APPLICATION_JSON, HttpStatus.OK);
        assertThat(body.get("dry_run")).isEqualTo(true);
        assertThat(body.get("applied")).isEqualTo(false);
        // C2: the plan is a versioned fact — the response names the state it was computed against
        assertThat(((Number) body.get("registry_version")).longValue()).isEqualTo(versionBefore);
        Map<String, Object> plan = plan(body);
        assertThat(((Number) plan.get("creates")).intValue()).isEqualTo(5);   // 2 providers + 3 models
        assertThat(((Number) plan.get("errors")).intValue()).isZero();

        assertThat(providers.count()).as("dry-run wrote provider rows").isZero();
        assertThat(models.count()).as("dry-run wrote model rows").isZero();
        assertThat(versions.currentVersion().orElse(0L)).as("dry-run bumped the version")
                .isEqualTo(versionBefore);
    }

    // ── M-PARTIAL's target ────────────────────────────────────────────────────

    @Test
    @DisplayName("all-or-nothing: ONE bad entry among valid ones → NOTHING applies (M-PARTIAL's target)")
    void oneBadEntryAppliesNothing() {
        String withOneBadModel = EXAMPLE_JSON.replace(
                "\"provider_name\": \"deepseek\", \"model_id\": \"deepseek-chat\"",
                "\"provider_name\": \"nowhere\", \"model_id\": \"deepseek-chat\"");
        long versionBefore = versions.currentVersion().orElse(0L);

        Map<String, Object> body = post("/admin/registry/import", withOneBadModel,
                MediaType.APPLICATION_JSON, HttpStatus.BAD_REQUEST);
        assertThat(body.get("applied")).isEqualTo(false);
        Map<String, Object> plan = plan(body);
        assertThat(((Number) plan.get("errors")).intValue()).isEqualTo(1);
        List<Map<String, Object>> errors = entries(plan).stream()
                .filter(e -> "ERROR".equals(e.get("action"))).toList();
        assertThat(errors).hasSize(1);
        assertThat((String) errors.get(0).get("message")).contains("unknown provider_name 'nowhere'");
        assertThat((String) errors.get(0).get("suggestion")).contains("add a provider entry");

        assertThat(providers.count()).as("valid providers applied despite the error").isZero();
        assertThat(models.count()).as("valid models applied despite the error").isZero();
        assertThat(versions.currentVersion().orElse(0L)).isEqualTo(versionBefore);
    }

    // ── M-PLAN-LIES' target ───────────────────────────────────────────────────

    @Test
    @DisplayName("apply responses carry the POST-BUMP registry_version (the convergence fact)")
    void applyCarriesTheBumpedVersion() {
        long before = versions.currentVersion().orElse(0L);
        Map<String, Object> body = post("/admin/registry/import", EXAMPLE_JSON,
                MediaType.APPLICATION_JSON, HttpStatus.OK);
        assertThat(body.get("applied")).isEqualTo(true);
        assertThat(((Number) body.get("registry_version")).longValue())
                .as("one import = one bump").isEqualTo(before + 1)
                .isEqualTo(versions.currentVersion().orElse(0L));
    }

    @Test
    @DisplayName("the plan's diff IS what apply does — exactly those fields change (M-PLAN-LIES' target)")
    void planDiffMatchesApply() {
        post("/admin/registry/import", EXAMPLE_JSON, MediaType.APPLICATION_JSON, HttpStatus.OK);

        String v2 = EXAMPLE_JSON.replace("\"input_per1k\": 0.005,", "\"input_per1k\": 0.007,")
                                .replace("\"context_window\": 128000,", "\"context_window\": 200000,");
        Map<String, Object> dryBody = post("/admin/registry/import?dry_run=true", v2,
                MediaType.APPLICATION_JSON, HttpStatus.OK);
        Map<String, Object> gpt4o = entries(plan(dryBody)).stream()
                .filter(e -> "openai/gpt-4o".equals(e.get("key"))).findFirst().orElseThrow();
        assertThat(gpt4o.get("action")).isEqualTo("UPDATE");
        Map<String, Object> diff = (Map<String, Object>) gpt4o.get("diff");
        assertThat(diff.keySet()).as("the plan names EXACTLY the changing fields")
                .containsExactlyInAnyOrder("input_per1k", "context_window");

        post("/admin/registry/import", v2, MediaType.APPLICATION_JSON, HttpStatus.OK);
        RegistryModel row = models.findAll().stream()
                .filter(m -> "gpt-4o".equals(m.getModelId())).findFirst().orElseThrow();
        assertThat(row.getInputPer1k()).isEqualByComparingTo("0.007");
        assertThat(row.getContextWindow()).isEqualTo(200000);
        assertThat(row.getOutputPer1k()).as("a field the plan did NOT name must not change")
                .isEqualByComparingTo("0.015");
    }

    // ── the round-trip pin ────────────────────────────────────────────────────

    @Test
    @DisplayName("round-trip: export → import → the plan is ALL-unchanged (phantom diffs = red)")
    void roundTripIsAllUnchanged() {
        post("/admin/registry/import", EXAMPLE_JSON, MediaType.APPLICATION_JSON, HttpStatus.OK);

        String exported = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/registry/export"), String.class).getBody();
        Map<String, Object> body = post("/admin/registry/import?dry_run=true", exported,
                MediaType.APPLICATION_JSON, HttpStatus.OK);
        Map<String, Object> plan = plan(body);
        assertThat(((Number) plan.get("errors")).intValue()).isZero();
        assertThat(((Number) plan.get("creates")).intValue()).isZero();
        assertThat(((Number) plan.get("updates")).intValue())
                .as("phantom diffs: %s", entries(plan)).isZero();
        assertThat(((Number) plan.get("unchanged")).intValue()).isEqualTo(5);
    }

    // ── lifecycle monotonicity holds through the import door ─────────────────

    @Test
    @DisplayName("import UPDATE obeys lifecycle monotonicity — the accidental un-retire is refused")
    void importCannotMoveLifecycleBackwards() {
        post("/admin/registry/import", EXAMPLE_JSON, MediaType.APPLICATION_JSON, HttpStatus.OK);
        String deprecate = EXAMPLE_JSON.replace(
                "\"input_per1k\": 0.005, \"output_per1k\": 0.015,",
                "\"input_per1k\": 0.005, \"output_per1k\": 0.015, \"lifecycle\": \"DEPRECATED\", "
                        + "\"retirement_date\": \"2027-01-01T00:00:00Z\",");
        post("/admin/registry/import", deprecate, MediaType.APPLICATION_JSON, HttpStatus.OK);

        // v3 sends the original file again — gpt-4o omits lifecycle (reads ACTIVE) → backwards
        Map<String, Object> body = post("/admin/registry/import", EXAMPLE_JSON,
                MediaType.APPLICATION_JSON, HttpStatus.BAD_REQUEST);
        Map<String, Object> gpt4o = entries(plan(body)).stream()
                .filter(e -> "openai/gpt-4o".equals(e.get("key"))).findFirst().orElseThrow();
        assertThat(gpt4o.get("action")).isEqualTo("ERROR");
        assertThat((String) gpt4o.get("message")).contains("lifecycle may not move backwards");
    }

    // ── YAML door ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("YAML parses through the same strict pipeline (snakeyaml → the wire DTOs)")
    void yamlParses() {
        String yaml = """
                providers:
                  - name: openai
                    adapter_type: openai
                    enabled: true
                models:
                  - provider_name: openai
                    model_id: gpt-4o
                    input_per1k: 0.005
                    output_per1k: 0.015
                    enabled: true
                """;
        Map<String, Object> body = post("/admin/registry/import?dry_run=true", yaml,
                MediaType.TEXT_PLAIN, HttpStatus.OK);
        assertThat(((Number) plan(body).get("creates")).intValue()).isEqualTo(2);
        assertThat(((Number) plan(body).get("errors")).intValue()).isZero();
    }

    @Test
    @DisplayName("unknown fields are ERRORS, not silently-dropped typos")
    void unknownFieldsRejected() {
        String typo = EXAMPLE_JSON.replace("\"context_window\"", "\"context_windw\"");
        var res = rest.withBasicAuth("admin", "pw").exchange(url("/admin/registry/import?dry_run=true"),
                org.springframework.http.HttpMethod.POST, jsonEntity(typo, MediaType.APPLICATION_JSON), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── gates + secrets ───────────────────────────────────────────────────────

    @Test
    @DisplayName("ADMIN-only: import and export refuse non-admins (the P4b gate pattern)")
    void adminOnly() {
        var imp = rest.withBasicAuth("viewer", "pw").exchange(url("/admin/registry/import?dry_run=true"),
                org.springframework.http.HttpMethod.POST,
                jsonEntity(EXAMPLE_JSON, MediaType.APPLICATION_JSON), Map.class);
        assertThat(imp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var exp = rest.withBasicAuth("viewer", "pw").getForEntity(url("/admin/registry/export"), Map.class);
        assertThat(exp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("export carries credential REFS only — a guaranteed-valued env var's VALUE never rides along")
    void exportNeverLeaksSecrets() {
        post("/admin/registry/import", EXAMPLE_JSON, MediaType.APPLICATION_JSON, HttpStatus.OK);
        String exported = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/registry/export"), String.class).getBody();

        assertThat(exported).contains("\"credential_ref\":\"env:PATH\"");
        String pathValue = System.getenv("PATH");
        assertThat(pathValue).isNotBlank();   // guaranteed on every OS we run on
        assertThat(exported).as("the RESOLVED value must never appear").doesNotContain(pathValue);
        assertThat(exported).doesNotContainIgnoringCase("api_key");
        assertThat(exported).doesNotContainIgnoringCase("\"secret");
    }

    // ── extra_headers: secret hygiene at the import door + the two redacted surfaces ──

    /** EXAMPLE_JSON with deepseek carrying one (legitimate, non-credential) extra header. */
    private static String withHeader(String headerJson) {
        return EXAMPLE_JSON.replace("\"timeout_ms\": 60000,",
                "\"extra_headers\": { " + headerJson + " },\n                  \"timeout_ms\": 60000,");
    }

    @Test
    @DisplayName("credential-shaped extra_headers refuse at the import door too (M-CRED-SHAPED-PASSES)")
    void credentialShapedHeadersRefuseAtTheImportDoor() {
        Map<String, Object> body = post("/admin/registry/import?dry_run=true",
                withHeader("\"x-api-key\": \"sk-nope\""), MediaType.APPLICATION_JSON, HttpStatus.OK);
        Map<String, Object> plan = plan(body);
        // 2, not 1: the refused provider never joins the union, so its in-file model cascades
        // to "unknown provider_name" — all-or-nothing either way.
        assertThat(((Number) plan.get("errors")).intValue()).isEqualTo(2);
        Map<String, Object> error = entries(plan).stream()
                .filter(e -> "provider".equals(e.get("kind")) && "deepseek".equals(e.get("key")))
                .findFirst().orElseThrow();
        assertThat((String) error.get("message")).contains("credential-shaped");
        assertThat((String) error.get("suggestion")).contains("credential_ref");
    }

    @Test
    @DisplayName("the plan's extra_headers diff is key names + digest, never values (M-PLAN-CARRIES-VALUES)")
    void planDiffRedactsExtraHeaderValues() {
        post("/admin/registry/import", withHeader("\"x-custom-tag\": \"before-value-11\""),
                MediaType.APPLICATION_JSON, HttpStatus.OK);

        ResponseEntity<String> res = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/registry/import?dry_run=true"), org.springframework.http.HttpMethod.POST,
                jsonEntity(withHeader("\"x-custom-tag\": \"after-value-22\""), MediaType.APPLICATION_JSON),
                String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        String wire = res.getBody();
        assertThat(wire).contains("x-custom-tag");            // WHICH key changed survives
        assertThat(wire).contains("sha256/");                 // …and THAT it changed (the digest)
        assertThat(wire).as("neither side's value crosses the wire")
                .doesNotContain("before-value-11").doesNotContain("after-value-22");
    }

    @Test
    @DisplayName("RULED: export redacts header values — redaction wins over round-trip, and the "
            + "sentinel refuses re-import with a steer (M-EXPORT-CARRIES-VALUES / M-SENTINEL-REIMPORTED)")
    void exportRedactsHeaderValuesAndTheSentinelRefusesReimport() {
        post("/admin/registry/import", withHeader("\"x-custom-tag\": \"before-value-11\""),
                MediaType.APPLICATION_JSON, HttpStatus.OK);

        String exported = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/registry/export"), String.class).getBody();
        assertThat(exported).contains("x-custom-tag");                    // the key survives
        assertThat(exported).contains("[redacted sha256/");               // the omission is IN the document
        assertThat(exported).as("an export never carries a header value out of the system")
                .doesNotContain("before-value-11");

        // The ruled cost, made loud instead of silent: a header-carrying export cannot round-trip.
        // Re-importing the sentinel refuses with a steer instead of writing it as a real value.
        Map<String, Object> body = post("/admin/registry/import?dry_run=true", exported,
                MediaType.APPLICATION_JSON, HttpStatus.OK);
        Map<String, Object> plan = plan(body);
        assertThat(((Number) plan.get("errors")).intValue()).isEqualTo(1);
        Map<String, Object> error = entries(plan).stream()
                .filter(e -> "deepseek".equals(e.get("key"))).findFirst().orElseThrow();
        assertThat((String) error.get("message")).contains("redact");
        assertThat((String) error.get("suggestion")).contains("re-enter");
    }

    // ── the boot-seed door (the importer bean, driven directly = a restart per call) ──

    @Test
    @DisplayName("seed door: empty registry + seed file → rows materialize; non-empty → skipped; bad file → never throws")
    void seedDoorLifecycle(@TempDir Path dir) throws Exception {
        Path seed = dir.resolve("seed.json");
        Files.writeString(seed, EXAMPLE_JSON);
        SeedFileImporter importer = new SeedFileImporter(importService, providers, models, seed.toString());

        importer.onReady();   // boot #1: empty registry → materialize
        assertThat(providers.count()).isEqualTo(2);
        assertThat(models.count()).isEqualTo(3);
        // UI-readable: the same rows through the list endpoint
        List<Map<String, Object>> listed = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/registry/models"), List.class).getBody();
        assertThat(listed).hasSize(3);

        Files.writeString(seed, EXAMPLE_JSON.replace("0.005", "0.009"));
        importer.onReady();   // boot #2: registry non-empty → seed IGNORED
        RegistryModel row = models.findAll().stream()
                .filter(m -> "gpt-4o".equals(m.getModelId())).findFirst().orElseThrow();
        assertThat(row.getInputPer1k()).as("non-empty registry must ignore the seed file")
                .isEqualByComparingTo("0.005");

        models.deleteAll();
        providers.deleteAll();
        Files.writeString(seed, "{ this is : not even yaml [");
        importer.onReady();   // boot #3: bad file → LOGS and continues, never throws
        assertThat(providers.count()).isZero();

        Files.writeString(seed, EXAMPLE_JSON.replace("\"name\": \"nowhere\"", "\"name\": \"nowhere\"")
                .replace("openai_compatible", "no_such_adapter"));
        importer.onReady();   // boot #4: parseable but invalid → rejected whole, boots anyway
        assertThat(providers.count()).as("a rejected seed applies nothing").isZero();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private String url(String p) {
        return "http://localhost:" + port + p;
    }

    private HttpEntity<String> jsonEntity(String body, MediaType type) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(type);
        return new HttpEntity<>(body, headers);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> post(String path, String body, MediaType type, HttpStatus expected) {
        ResponseEntity<Map> res = rest.withBasicAuth("admin", "pw")
                .exchange(url(path), org.springframework.http.HttpMethod.POST, jsonEntity(body, type), Map.class);
        assertThat(res.getStatusCode()).as("POST %s → %s", path, res.getBody()).isEqualTo(expected);
        return res.getBody();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> plan(Map<String, Object> body) {
        return (Map<String, Object>) body.get("plan");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Map<String, Object> plan) {
        return (List<Map<String, Object>>) plan.get("entries");
    }
}
