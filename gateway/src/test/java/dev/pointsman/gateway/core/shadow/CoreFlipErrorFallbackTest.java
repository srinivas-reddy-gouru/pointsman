package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.core.store.CoreStore;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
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

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-3b's LICENCE PIN, the flip edition - the sibling of CORE-2b's
 * ShadowNeverAffectsRequestTest. With the core DECIDING, an evaluation that throws on every
 * call must degrade to exactly the pre-flip behaviour: the old decision is served in both
 * directions, every failure is a counted {@code reason=error} fallback, and no request
 * breaks. The invocation counter proves the broken evaluation was actually reached - a pin
 * that passes because the decider never ran would be vacuous.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CoreFlipErrorFallbackTest {

    static final AtomicLong INVOCATIONS = new AtomicLong();

    @TestConfiguration
    static class BrokenEvaluation {
        @Bean
        @Primary
        ShadowAuthz brokenDecidingShadowAuthz(CoreStore store, MeterRegistry meters) {
            // coreDecides=true hard-wired: this context IS the flipped world, evaluation broken
            return new ShadowAuthz(store, meters, true, true) {
                @Override
                protected Evaluation evaluate(UUID accountId, TargetKind targetKind,
                                              UUID targetId, dev.pointsman.gateway.core.grant.Role required) {
                    INVOCATIONS.incrementAndGet();
                    throw new IllegalStateException("core store unavailable while deciding");
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MeterRegistry meters;

    UUID orgA, orgB;
    UUID wsX, wsZ;

    @BeforeEach
    void seed() {
        apps.deleteAll();
        orgs.deleteAll();
        accounts.deleteAll();
        orgA = orgs.save(new Organization("Org A")).getId();
        orgB = orgs.save(new Organization("Org B")).getId();
        wsX = apps.save(new App("ws-x", orgA)).getId();
        wsZ = apps.save(new App("ws-z", orgB)).getId();
        accounts.save(new AdminAccount("err-ta", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgA));
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private double errorFallbacks() {
        return meters.counter("pointsman.authz.core.fallback", "gate", "workspace.visible", "reason", "error").count();
    }

    @Test
    @DisplayName("evaluation throwing on every call while the core decides: old answers served both directions, every failure a counted error fallback")
    void brokenEvaluationDegradesToOldDecisions() {
        long invocationsBefore = INVOCATIONS.get();
        double fallbacksBefore = errorFallbacks();

        assertThat(rest.withBasicAuth("err-ta", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.withBasicAuth("err-ta", "pw")
                .getForEntity(url("/admin/apps/" + wsZ + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(INVOCATIONS.get())
                .as("the broken evaluation was actually reached")
                .isGreaterThan(invocationsBefore);
        assertThat(errorFallbacks())
                .as("each visible-gate failure counted as reason=error")
                .isEqualTo(fallbacksBefore + 2);
    }
}
