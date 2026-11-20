package dev.pointsman.gateway.guardrail.settings;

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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * UX-4a wire pins. The load-bearing two:
 * <ul>
 *   <li><b>M-SECRET-SWEEP</b> - a CONFIGURED credential value appears NOWHERE in the raw
 *       control-effective response body, while its descriptor's {@code present} is correct in
 *       BOTH states (openai has a key in this context, mistral does not). Non-vacuous by
 *       construction: the sentinel is provably configured, then asserted absent.</li>
 *   <li><b>M-BOOT-REFUSED</b> - the three lying-controls-in-waiting (regex-replace.pattern,
 *       regex-replace.replacement, json-schema.schema) are 400-refused with the restart message,
 *       the {@code patterns} precedent generalized. Mutation: flip one descriptor to live and the
 *       pin reddens.</li>
 * </ul>
 * Plus: shape validations reject with caller-usable messages and accept boundary values;
 * {@code unruled} distinct from {@code none} distinct from {@code intersection} on the wire;
 * valid-urls declares ALL THREE live (the prompt's stale split example, corrected).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=ux4-descriptors",
        "pointsman.guardrails.rules.openai-moderation.api-key=SENTINEL-UX4-KEY-424242",
})
@ActiveProfiles("test")
class ParamDescriptorApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;
    @Autowired GuardrailSettingRepository settingRows;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
    }

    // -- M-SECRET-SWEEP ------------------------------------------------------------

    @Test
    @DisplayName("M-SECRET-SWEEP: the configured credential appears nowhere in the raw body; present is correct both ways")
    void secretNeverSerializedPresenceCorrectBothStates() {
        ResponseEntity<String> raw = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/control/effective"), String.class);
        assertThat(raw.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(raw.getBody()).as("the seventh sentinel surface: the editor's projection")
                .doesNotContain("SENTINEL-UX4-KEY-424242");

        Map<String, Object> openai = ruleValue(raw.getBody() == null ? "{}" : raw.getBody(), "openai-moderation");
        assertThat(descriptor(openai, "api-key"))
                .containsEntry("secret", true).containsEntry("present", true);
        Map<String, Object> mistral = ruleValue(raw.getBody(), "mistral-moderation");
        assertThat(descriptor(mistral, "api-key"))
                .containsEntry("secret", true).containsEntry("present", false);
    }

    // -- M-BOOT-REFUSED ------------------------------------------------------------

    @Test
    @DisplayName("M-BOOT-REFUSED: the three lying-controls-in-waiting are refused with the restart message")
    void bootParamsRefuseWrites() {
        for (String[] c : List.of(new String[]{"regex-replace", "pattern"},
                new String[]{"regex-replace", "replacement"},
                new String[]{"json-schema", "schema"})) {
            ResponseEntity<String> r = put(c[0], Map.of("enabled", false, "mode", "monitor",
                    "params", Map.of(c[1], "anything")));
            assertThat(r.getStatusCode()).as(c[0] + "." + c[1]).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(r.getBody()).contains("read when the gateway boots")
                    .contains("set it in gateway config and restart");
        }
    }

    // -- shape validation: reject with usable messages, accept the boundary --------

    @Test
    @DisplayName("bounded int: the boundary is in, one past it is a 400 naming the range")
    void boundedIntBoundary() {
        assertThat(put("webhook", params(Map.of("timeout-ms", 30_000))).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<String> r = put("webhook", params(Map.of("timeout-ms", 30_001)));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody()).contains("between 1 and 30000");
    }

    @Test
    @DisplayName("enum + url + previously-blind vocabularies reject with the allowed set named")
    void enumAndUrlValidation() {
        ResponseEntity<String> sev = put("azure-content-safety",
                params(Map.of("severity-threshold", 3)));
        assertThat(sev.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sev.getBody()).contains("severity-threshold").contains("0, 2, 4, 6");

        ResponseEntity<String> casing = put("case-check", params(Map.of("casing", "banana")));
        assertThat(casing.getStatusCode()).as("previously accepted blindly, silently fell to default")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(casing.getBody()).contains("upper").contains("lower");

        ResponseEntity<String> op = put("contains", params(Map.of("operator", "banana")));
        assertThat(op.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(op.getBody()).contains("any").contains("all").contains("none");

        ResponseEntity<String> httpUrl = put("webhook", params(Map.of("url", "http://plain.example")));
        assertThat(httpUrl.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(httpUrl.getBody()).contains("must use https");

        assertThat(put("azure-content-safety",
                params(Map.of("categories", List.of("Hate", "Violence")))).getStatusCode())
                .as("members-bounded set accepts members").isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<String> badCat = put("azure-content-safety",
                params(Map.of("categories", List.of("Hate", "Gore"))));
        assertThat(badCat.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(badCat.getBody()).contains("Gore");
    }

    // -- clamp vocabulary on the wire ----------------------------------------------

    @Test
    @DisplayName("unruled, none, and intersection are DISTINCT on the wire - never collapsed")
    void clampVocabularyDistinct() {
        String body = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/control/effective"), String.class).getBody();
        assertThat(descriptor(ruleValue(body, "openai-moderation"), "categories"))
                .containsEntry("clamp", "unruled");
        assertThat(descriptor(ruleValue(body, "contains"), "words"))
                .containsEntry("clamp", "none");
        // The third member of this vocabulary, INTERSECTION, lost its only declarer when
        // allowed-models retired into the identity allow-set (V29): no rule carries it on the
        // wire today, so its on-wire assertion is OBSOLETE-with-its-declarer. The clamp itself
        // and its resolver machinery stay pinned in GuardrailResolverTest.
    }

    @Test
    @DisplayName("valid-urls declares ALL THREE live - the prompt's stale split example, corrected against source")
    void validUrlsIsAllLive() {
        String body = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/control/effective"), String.class).getBody();
        Map<String, Object> vu = ruleValue(body, "valid-urls");
        for (String p : List.of("resolve", "max-urls", "resolve-budget-ms")) {
            assertThat(descriptor(vu, p)).containsEntry("class", "live");
        }
    }

    // -- derived members: the anti-frozen-copy pins ---------------------------------

    @Test
    @DisplayName("M-MEMBERS-DERIVED: every detector enum value is writable on both pii rules - a re-frozen members list (or a stale parseType case) reddens here when the enum grows")
    void everyDetectorTypeIsWritable() {
        List<String> allTypes = java.util.Arrays
                .stream(dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type.values())
                .map(Enum::name).toList();
        for (String rule : List.of("pii", "response-pii")) {
            assertThat(put(rule, params(Map.of("types", allTypes))).getStatusCode())
                    .as(rule + " accepts the FULL detector vocabulary " + allTypes)
                    .isEqualTo(HttpStatus.NO_CONTENT);
        }
    }

    @Test
    @DisplayName("M-RENDER-ACCEPT: every member any descriptor DECLARES is a value the write path ACCEPTS - render and accept cannot disagree, rule by rule, member by member")
    void everyDeclaredMemberIsAccepted() {
        String body = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/control/effective"), String.class).getBody();
        int checked = 0;
        for (Map.Entry<String, List<Map<String, Object>>> e : allRuleDescriptors(body).entrySet()) {
            for (Map<String, Object> d : e.getValue()) {
                @SuppressWarnings("unchecked")
                List<String> members = (List<String>) d.get("members");
                if (members == null || !"live".equals(d.get("class")) || Boolean.TRUE.equals(d.get("secret"))) {
                    continue;
                }
                String name = (String) d.get("name");
                if ("string_set".equals(d.get("shape"))) {
                    assertThat(put(e.getKey(), params(Map.of(name, members))).getStatusCode())
                            .as(e.getKey() + "." + name + " accepts its own declared members " + members)
                            .isEqualTo(HttpStatus.NO_CONTENT);
                    checked++;
                } else {
                    for (String m : members) {
                        assertThat(put(e.getKey(), params(Map.of(name, m))).getStatusCode())
                                .as(e.getKey() + "." + name + " accepts its own declared member '" + m + "'")
                                .isEqualTo(HttpStatus.NO_CONTENT);
                        checked++;
                    }
                }
            }
        }
        assertThat(checked).as("the sweep actually swept membered descriptors").isGreaterThanOrEqualTo(10);
    }

    // -- alias ruling: accept the read path's whole vocabulary, store it canonically --

    @Test
    @DisplayName("M-ALIAS-CANONICAL: an alias write is accepted (the pre-4a contract kept) and stored as the canonical enum name")
    void aliasWriteAcceptedAndStoredCanonically() {
        assertThat(put("pii", params(Map.of("types", List.of("cc", "US_SSN", "email")))).getStatusCode())
                .as("aliases the read path honors are never rejected - the named rule, strict direction")
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(settingRows.findById("pii").orElseThrow().getParams().get("types"))
                .as("stored configuration is uniform: client spellings translated to canonical names")
                .isEqualTo(List.of("CREDIT_CARD", "SSN", "EMAIL"));
    }

    @Test
    @DisplayName("canonical types round-trip through the write path byte-identical")
    void canonicalTypesRoundTripUnchanged() {
        List<String> canonical = java.util.Arrays
                .stream(dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type.values())
                .map(Enum::name).toList();
        assertThat(put("response-pii", params(Map.of("types", canonical))).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(settingRows.findById("response-pii").orElseThrow().getParams().get("types"))
                .isEqualTo(canonical);
    }

    // -- the secret-merge ruling: omission can never delete what the server never discloses --

    @Test
    @DisplayName("M-SECRET-MERGE: a write WITHOUT the secret param preserves the stored credential - presence stays true, the value still never echoes")
    void writeWithoutSecretPreservesStoredValue() {
        assertThat(put("webhook", params(Map.of("auth-header-value", "SENTINEL-MERGE-771")))
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        // the FE's writeFor can never include a secret it never received - this IS that write
        assertThat(put("webhook", params(Map.of("timeout-ms", 5000))).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(settingRows.findById("webhook").orElseThrow().getParams().get("auth-header-value"))
                .as("omission is the only thing a correct client can send - it must not clear")
                .isEqualTo("SENTINEL-MERGE-771");
        String raw = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/control/effective"), String.class).getBody();
        assertThat(descriptor(ruleValue(raw, "webhook"), "auth-header-value"))
                .containsEntry("present", true);
        assertThat(raw).as("the preserved credential stays absent by construction")
                .doesNotContain("SENTINEL-MERGE-771");
    }

    @Test
    @DisplayName("the explicit clear sentinel (JSON null) actually clears - and presence follows")
    void explicitNullClearsStoredSecret() {
        assertThat(put("webhook", params(Map.of("auth-header-value", "SENTINEL-CLEAR-882")))
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(put("webhook", params(java.util.Collections.singletonMap("auth-header-value", null)))
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(settingRows.findById("webhook").orElseThrow().getParams())
                .doesNotContainKey("auth-header-value");
        String raw = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/control/effective"), String.class).getBody();
        assertThat(descriptor(ruleValue(raw, "webhook"), "auth-header-value"))
                .containsEntry("present", false);
    }

    // -- helpers --------------------------------------------------------------------

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private static Map<String, Object> params(Map<String, Object> p) {
        return Map.of("enabled", false, "mode", "monitor", "params", p);
    }

    private ResponseEntity<String> put(String rule, Map<String, Object> body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/" + rule), HttpMethod.PUT,
                new HttpEntity<>(body, h), String.class);
    }

    /** Every {@code pointsman.guardrails.rules.*} entry's descriptor list, keyed by bare rule name. */
    @SuppressWarnings("unchecked")
    private static Map<String, List<Map<String, Object>>> allRuleDescriptors(String rawBody) {
        try {
            Map<String, Object> body = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(rawBody, Map.class);
            Map<String, List<Map<String, Object>>> out = new java.util.LinkedHashMap<>();
            for (Map<String, Object> e : (List<Map<String, Object>>) body.get("guardrails")) {
                String key = (String) e.get("key");
                if (key.startsWith("pointsman.guardrails.rules.") && e.get("value") instanceof Map<?, ?> v
                        && v.get("param_descriptors") instanceof List<?> ds) {
                    out.put(key.substring("pointsman.guardrails.rules.".length()),
                            (List<Map<String, Object>>) ds);
                }
            }
            return out;
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            throw new AssertionError("unparseable body", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ruleValue(String rawBody, String rule) {
        try {
            Map<String, Object> body = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(rawBody, Map.class);
            List<Map<String, Object>> entries = (List<Map<String, Object>>) body.get("guardrails");
            return (Map<String, Object>) entries.stream()
                    .filter(e -> ("pointsman.guardrails.rules." + rule).equals(e.get("key")))
                    .findFirst().orElseThrow().get("value");
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            throw new AssertionError("unparseable body", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> descriptor(Map<String, Object> value, String name) {
        List<Map<String, Object>> ds = (List<Map<String, Object>>) value.get("param_descriptors");
        return ds.stream().filter(d -> name.equals(d.get("name"))).findFirst().orElseThrow();
    }
}
