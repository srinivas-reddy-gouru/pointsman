package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The P1a security-finding guard: provider configs are GLOBAL (every org routes through them), so
 * {@code /admin/registry/providers} is ADMIN-only — an org-scoped TENANT_ADMIN or VIEWER must
 * never read or write it. Before P1a the controller had NO {@code @PreAuthorize} while its javadoc
 * claimed "ADMIN-gated": any viewer could CRUD global providers (cross-tenant escalation).
 *
 * <p>Mutation-proven: remove the class-level {@code @PreAuthorize("hasRole('ADMIN')")} from
 * {@link RegistryProviderAdminController} → the write test here goes red (201 instead of 403).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class RegistryProviderGuardTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AdminAccountRepository accounts;
    @Autowired
    OrganizationRepository orgs;
    @Autowired
    PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        orgs.deleteAll();
        var org = orgs.save(new Organization("Some Org"));
        String pw = passwordEncoder.encode("pw");
        accounts.save(new AdminAccount("root", pw, Role.ADMIN));
        accounts.save(new AdminAccount("ta", pw, Role.TENANT_ADMIN, org.getId()));
        accounts.save(new AdminAccount("peek", pw, Role.VIEWER, org.getId()));
    }

    private String url() {
        return "http://localhost:" + port + "/admin/registry/providers";
    }

    @Test
    void pagedRegistryReadsKeepTheAdminBoundaryAndValidateBounds() {
        for (String path : java.util.List.of("providers/page", "models/page")) {
            String endpoint = "http://localhost:" + port + "/admin/registry/" + path;
            assertThat(rest.withBasicAuth("root", "pw").getForEntity(endpoint, String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(rest.withBasicAuth("root", "pw").getForEntity(endpoint + "?size=101", String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(rest.getForEntity(endpoint, String.class).getStatusCode().is4xxClientError()).isTrue();
            assertThat(rest.withBasicAuth("peek", "pw").getForEntity(endpoint, String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(rest.withBasicAuth("ta", "pw").getForEntity(endpoint, String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        String availability = "http://localhost:" + port + "/admin/registry/models/availability";
        assertThat(rest.withBasicAuth("root", "pw").postForEntity(availability, java.util.List.of("missing"), String.class).getBody()).isEqualTo("[]");
        assertThat(rest.withBasicAuth("peek", "pw").postForEntity(availability, java.util.List.of("missing"), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void orgScopedRolesCanNeitherReadNorWriteGlobalProviderConfig() {
        for (String user : new String[] {"ta", "peek"}) {
            assertThat(rest.withBasicAuth(user, "pw").getForEntity(url(), String.class).getStatusCode())
                    .as("%s must not READ global provider config", user)
                    .isEqualTo(HttpStatus.FORBIDDEN);
            ResponseEntity<String> write = rest.withBasicAuth(user, "pw")
                    .postForEntity(url(), Map.of("name", "rogue-provider"), String.class);
            assertThat(write.getStatusCode())
                    .as("%s must not WRITE global provider config (the pre-P1a escalation)", user)
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    /** Batch 55, Q10.09: even the ADMIN cannot point a provider row at metadata, link-local or an unlisted internal host;
     *  the test profile lists loopback (WireMock), exactly as a deployment lists a self-hosted provider. No request is
     *  made to any of these addresses: the refusal happens at the write. */
    @Test
    void anAdminSetDestinationIsJudgedAtTheWrite() {
        for (String url : new String[] {"http://169.254.169.254/latest", "http://[fd00:ec2::254]/", "http://10.20.30.40:8080",
                "http://192.168.1.10", "https://user:pw@api.example.com"}) {
            ResponseEntity<String> r = rest.withBasicAuth("root", "pw").postForEntity(url(), Map.of("name", "dest-probe",
                    "adapter_type", "openai_compatible", "base_url", url, "credential_ref", "env:HOME", "enabled", false), String.class);
            assertThat(r.getStatusCode()).as(url + " -> " + r.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        ResponseEntity<String> listed = rest.withBasicAuth("root", "pw").postForEntity(url(), Map.of("name", "dest-loopback",
                "adapter_type", "openai_compatible", "base_url", "http://127.0.0.1:9", "credential_ref", "env:HOME", "enabled", false),
                String.class);
        assertThat(listed.getStatusCode().is2xxSuccessful()).as("a listed self-hosted address: " + listed.getBody()).isTrue();
        ResponseEntity<String> host = rest.withBasicAuth("root", "pw").postForEntity(url(), Map.of("name", "dest-host",
                "adapter_type", "openai_compatible", "base_url", "http://127.0.0.1:9", "credential_ref", "env:HOME",
                "extra_headers", Map.of("Host", "internal.example"), "enabled", false), String.class);
        assertThat(host.getStatusCode()).as("Host is a reserved header: " + host.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void globalAdminStillOperatesTheRegistry() {
        assertThat(rest.withBasicAuth("root", "pw").getForEntity(url(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }
}
