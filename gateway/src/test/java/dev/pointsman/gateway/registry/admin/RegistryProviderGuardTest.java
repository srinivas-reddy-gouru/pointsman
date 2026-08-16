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

    @Test
    void globalAdminStillOperatesTheRegistry() {
        assertThat(rest.withBasicAuth("root", "pw").getForEntity(url(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }
}
