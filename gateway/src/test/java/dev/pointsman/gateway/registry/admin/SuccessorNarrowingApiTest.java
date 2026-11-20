package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * N-2a — the capability-narrowing derivation, pinned END-TO-END at all three backend doors
 * (Ruling S: read view = the durable primary, write response = the D-S2-4-mirror courtesy,
 * import plan = visible-before-apply). Raw-JSON assertions so the wire shape is the thing pinned.
 *
 * <ul>
 *   <li><b>Warn-on-narrowing:</b> a retired model claiming image+tools whose successor covers
 *       neither → the write succeeds (200/201 — the operator may downgrade deliberately) AND
 *       carries warnings NAMING image and tools. RED before the derivation existed.</li>
 *   <li><b>Silence-on-superset (the no-cry-wolf half, pinned as hard as the warning):</b> a
 *       successor with equal-or-wider capability → NO warnings, write and read both. A spurious
 *       warning trains operators to click through the real one.</li>
 *   <li><b>Provenance-independence:</b> the SAME narrowing edge created through the import door
 *       yields the SAME warning on the read view as one created through the direct API — the
 *       single-derivation architecture covers every door (the seed door shares the import
 *       pipeline: SeedFileImporter → RegistryImportService). And the import PLAN carries the
 *       warning before apply.</li>
 *   <li><b>REQ-REG-03/04 unchanged:</b> the hard-rejects still reject — N-2a adds a non-blocking
 *       warning, it does not change what is rejected.</li>
 * </ul>
 *
 * <p>OWN Spring context (registry writes bump registry_version and reload the snapshot —
 * the RegistryModelWireFormatTest precedent).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=successor-narrowing")
@ActiveProfiles("test")
class SuccessorNarrowingApiTest {

    @LocalServerPort int port;

    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired RegistryModelRepository models;
    @Autowired RegistryProviderRepository providers;
    @Autowired PasswordEncoder passwordEncoder;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void seed() {
        models.deleteAll();
        providers.deleteAll();
        accounts.deleteAll();
        accounts.save(new AdminAccount("root", passwordEncoder.encode("pw"), Role.ADMIN));
        ResponseEntity<String> provider = admin().postForEntity(url("/admin/registry/providers"),
                json("""
                        {"name":"n2-prov","adapter_type":"openai_compatible",
                         "base_url":"http://localhost:9","credential_ref":"env:N2_PROV_KEY"}"""),
                String.class);
        assertThat(provider.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // ── warn-on-narrowing + the write-response courtesy ────────────────────────────

    @Test
    @DisplayName("a narrowing successor edge succeeds AND the write response names what is lost")
    void writeResponseCarriesNarrowingWarnings() throws Exception {
        createModel("m-new", """
                {"input_modalities":["text"],"features":["json_mode"]}""", null, null);

        ResponseEntity<String> retired = createRetired("m-old", """
                {"input_modalities":["text","image"],"features":["tools","json_mode"]}""", "m-new");

        assertThat(retired.getStatusCode()).as("the write must SUCCEED — warning, not rejection")
                .isEqualTo(HttpStatus.CREATED);
        List<String> warnings = warningsOf(retired.getBody());
        assertThat(warnings).as("the warning must NAME the lost capabilities").isNotEmpty();
        assertThat(String.join(" ", warnings)).contains("image").contains("tools");
        assertThat(String.join(" ", warnings)).as("covered capability never named").doesNotContain("json_mode");
    }

    @Test
    @DisplayName("the READ view carries the same narrowing — the durable, provenance-independent surface")
    void readViewCarriesTheNarrowing() throws Exception {
        createModel("m-new", """
                {"input_modalities":["text"],"features":[]}""", null, null);
        createRetired("m-old", """
                {"input_modalities":["text","image"],"features":[]}""", "m-new");

        String list = admin().getForEntity(url("/admin/registry/models"), String.class).getBody();
        List<String> warnings = warningsOfListEntry(list, "m-old");
        assertThat(String.join(" ", warnings)).contains("image");
    }

    // ── silence-on-superset — pinned as hard as the warning ─────────────────────────

    @Test
    @DisplayName("no-cry-wolf: an equal-or-superset successor produces NO warning, write and read")
    void supersetSuccessorIsSilent() throws Exception {
        createModel("m-wider", """
                {"input_modalities":["text","image","audio"],"features":["tools","json_mode"]}""", null, null);
        ResponseEntity<String> retired = createRetired("m-old", """
                {"input_modalities":["text","image"],"features":["tools"]}""", "m-wider");

        assertThat(retired.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(warningsOf(retired.getBody()))
                .as("superset → SILENT; a spurious warning is the cry-wolf failure").isEmpty();

        String list = admin().getForEntity(url("/admin/registry/models"), String.class).getBody();
        assertThat(warningsOfListEntry(list, "m-old")).isEmpty();
    }

    // ── the import door: plan visibility + provenance-independence ──────────────────

    @Test
    @DisplayName("the import PLAN carries the narrowing before apply; the applied edge reads identically")
    void importPlanAndProvenanceIndependence() throws Exception {
        String doc = """
                {"providers":[{"name":"n2-prov2","adapter_type":"openai_compatible",
                               "base_url":"http://localhost:9","credential_ref":"env:N2B_KEY"}],
                 "models":[
                   {"provider_name":"n2-prov2","model_id":"i-new","input_per1k":0.001,"output_per1k":0.002,
                    "capabilities":{"input_modalities":["text"],"features":[]},"enabled":true},
                   {"provider_name":"n2-prov2","model_id":"i-old","input_per1k":0.001,"output_per1k":0.002,
                    "capabilities":{"input_modalities":["text","image"],"features":["tools"]},
                    "lifecycle":"RETIRED","successor_model":"i-new","enabled":true}]}""";

        // 1. dry-run: the PLAN names the narrowing before anything is written
        ResponseEntity<String> plan = admin().postForEntity(
                url("/admin/registry/import?dry_run=true"), json(doc), String.class);
        assertThat(plan.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<String> planWarnings = planEntryWarnings(plan.getBody(), "i-old");
        assertThat(String.join(" ", planWarnings)).contains("image").contains("tools");

        // 2. apply through the IMPORT door, then read: the SAME warning, same derivation —
        //    provenance-independence (the pin that proves one derivation covers every door).
        ResponseEntity<String> applied = admin().postForEntity(
                url("/admin/registry/import"), json(doc), String.class);
        assertThat(applied.getStatusCode()).isEqualTo(HttpStatus.OK);
        String list = admin().getForEntity(url("/admin/registry/models"), String.class).getBody();
        List<String> readWarnings = warningsOfListEntry(list, "i-old");
        assertThat(String.join(" ", readWarnings)).contains("image").contains("tools");
    }

    // ── the hard-rejects are untouched ──────────────────────────────────────────────

    @Test
    @DisplayName("REQ-REG-03/04 unchanged: a successor referencing a RETIRED model still hard-rejects")
    void hardRejectsUnchanged() throws Exception {
        createModel("m-sunk", """
                {"input_modalities":["text"],"features":[]}""", "RETIRED", null, true);
        ResponseEntity<String> bad = createRetired("m-old", """
                {"input_modalities":["text"],"features":[]}""", "m-sunk");
        assertThat(bad.getStatusCode()).as("warning never replaces the hard-reject")
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private void createModel(String id, String caps, String lifecycle, String successor) {
        createModel(id, caps, lifecycle, successor, false);
    }

    private void createModel(String id, String caps, String lifecycle, String successor, boolean ackNoSuccessor) {
        String body = "{\"provider_name\":\"n2-prov\",\"model_id\":\"" + id + "\","
                + "\"input_per1k\":0.001,\"output_per1k\":0.002,\"enabled\":true,"
                + "\"capabilities\":" + caps
                + (lifecycle != null ? ",\"lifecycle\":\"" + lifecycle + "\"" : "")
                + (successor != null ? ",\"successor_model\":\"" + successor + "\"" : "")
                + (ackNoSuccessor ? ",\"no_successor_ack\":true" : "")
                + "}";
        ResponseEntity<String> r = admin().postForEntity(url("/admin/registry/models"), json(body), String.class);
        assertThat(r.getStatusCode()).as("fixture create for '%s': %s", id, r.getBody())
                .isEqualTo(HttpStatus.CREATED);
    }

    private ResponseEntity<String> createRetired(String id, String caps, String successor) {
        String body = "{\"provider_name\":\"n2-prov\",\"model_id\":\"" + id + "\","
                + "\"input_per1k\":0.001,\"output_per1k\":0.002,\"enabled\":true,"
                + "\"capabilities\":" + caps + ",\"lifecycle\":\"RETIRED\","
                + "\"successor_model\":\"" + successor + "\"}";
        return admin().postForEntity(url("/admin/registry/models"), json(body), String.class);
    }

    @SuppressWarnings("unchecked")
    private List<String> warningsOf(String body) throws Exception {
        Map<String, Object> map = json.readValue(body, Map.class);
        Object w = map.get("warnings");
        return w == null ? List.of() : (List<String>) w;
    }

    @SuppressWarnings("unchecked")
    private List<String> warningsOfListEntry(String listBody, String modelId) throws Exception {
        List<Map<String, Object>> rows = json.readValue(listBody, List.class);
        Map<String, Object> row = rows.stream()
                .filter(m -> modelId.equals(m.get("model_id"))).findFirst().orElseThrow();
        Object w = row.get("warnings");
        return w == null ? List.of() : (List<String>) w;
    }

    @SuppressWarnings("unchecked")
    private List<String> planEntryWarnings(String body, String key) throws Exception {
        Map<String, Object> map = json.readValue(body, Map.class);
        Map<String, Object> plan = (Map<String, Object>) map.get("plan");
        List<Map<String, Object>> entries = (List<Map<String, Object>>) plan.get("entries");
        Map<String, Object> entry = entries.stream()
                .filter(e -> "model".equals(e.get("kind")) && String.valueOf(e.get("key")).contains(key))
                .findFirst().orElseThrow();
        Object w = entry.get("warnings");
        return w == null ? List.of() : (List<String>) w;
    }

    private TestRestTemplate admin() {
        return rest.withBasicAuth("root", "pw");
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private HttpEntity<String> json(String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, h);
    }
}
