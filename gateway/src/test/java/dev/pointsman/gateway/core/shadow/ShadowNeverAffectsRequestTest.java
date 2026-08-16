package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.core.store.CoreStore;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.WorkspaceMembership;
import dev.pointsman.gateway.tenancy.WorkspaceMembershipRepository;
import dev.pointsman.gateway.tenancy.WorkspaceRole;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-2b's LOAD-BEARING PIN: a comparator that throws on EVERY invocation changes nothing.
 * This context installs a deliberately broken ShadowAuthz (@Primary, throws before doing any
 * work) and drives the same authorization flows the security suite pins - the visible-404
 * probe guard, the manage 403, the member's legitimate use - asserting the exact status codes
 * the unbroken world produces. This pin is the entire licence for putting unproven code on
 * the request path. Mutation: remove the call-site catch in WorkspaceScope.observe and this
 * class reddens.
 *
 * <p>The invocation counter proves the broken comparator was actually CALLED on these flows -
 * a pin that passes because the shadow never ran would be vacuous.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ShadowNeverAffectsRequestTest {

    static final AtomicLong INVOCATIONS = new AtomicLong();

    @TestConfiguration
    static class BrokenShadow {
        @Bean
        @Primary
        ShadowAuthz brokenShadowAuthz(CoreStore store, MeterRegistry meters) {
            return new ShadowAuthz(store, meters, true, false) {
                @Override
                public Outcome compare(String gate, UUID accountId, TargetKind targetKind,
                                       UUID targetId, dev.pointsman.gateway.core.grant.Role required,
                                       boolean oldAllowed) {
                    INVOCATIONS.incrementAndGet();
                    throw new IllegalStateException("deliberately broken comparator");
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired WorkspaceMembershipRepository memberships;
    @Autowired PasswordEncoder passwordEncoder;

    UUID orgA;
    UUID orgB;
    UUID wsX;
    UUID wsZ;

    @BeforeEach
    void seed() {
        memberships.deleteAll();
        apps.deleteAll();
        orgs.deleteAll();
        accounts.deleteAll();
        orgA = orgs.save(new Organization("Org A")).getId();
        orgB = orgs.save(new Organization("Org B")).getId();
        wsX = apps.save(new App("ws-x", orgA)).getId();
        wsZ = apps.save(new App("ws-z", orgB)).getId();
        String pw = passwordEncoder.encode("pw");
        accounts.save(new AdminAccount("ta-a", pw, Role.TENANT_ADMIN, orgA));
        AdminAccount member = accounts.save(new AdminAccount("member-x", pw, Role.VIEWER, orgA));
        memberships.save(new WorkspaceMembership(member.getId(), wsX, WorkspaceRole.MEMBER));
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    @Test
    @DisplayName("every authorization outcome is unchanged while the comparator throws on every call")
    void authorizationUnchangedUnderBrokenComparator() {
        long before = INVOCATIONS.get();

        // allow path: the tenant admin lists a visible workspace's members (visible + read)
        assertThat(rest.withBasicAuth("ta-a", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // the 404 probe guard: a foreign org's workspace stays invisible, never 403
        assertThat(rest.withBasicAuth("ta-a", "pw")
                .getForEntity(url("/admin/apps/" + wsZ + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        // the manage 403: a MEMBER inviting is still visible-but-forbidden (body shape matches
        // the security suite: account_id + workspace_role)
        UUID invitee = accounts.save(new AdminAccount("invitee",
                passwordEncoder.encode("pw"), Role.VIEWER, orgA)).getId();
        assertThat(rest.withBasicAuth("member-x", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", invitee.toString(), "workspace_role", "MEMBER"), String.class)
                .getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // non-vacuity: the broken comparator was genuinely invoked on these flows
        assertThat(INVOCATIONS.get())
                .as("the shadow ran and threw on every call, and nothing above noticed")
                .isGreaterThan(before);
    }

    @Test
    @DisplayName("the member's legitimate powers keep working too - allow paths with a deny-role nearby")
    void memberUseStillWorks() {
        assertThat(rest.withBasicAuth("member-x", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat((List<?>) rest.withBasicAuth("ta-a", "pw")
                .getForEntity(url("/admin/organizations/" + orgA + "/apps"), Map.class)
                .getBody().get("items")).hasSize(1);
    }
}
