package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.Outcome;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-2b: the shadow is switchable off - a configuration change, not a deployment. With the
 * flag off, compare() returns immediately: no reads, no counters, even for a fixture that
 * would otherwise AGREE. Mutation: drop the flag guard and this reddens.
 */
@SpringBootTest(properties = "pointsman.shadow.authz.enabled=false")
@ActiveProfiles("test")
class ShadowFlagOffTest {

    @Autowired ShadowAuthz shadow;
    @Autowired DataSource dataSource;
    @Autowired MeterRegistry meters;

    @Test
    @DisplayName("flag off: no comparison happens, no counter moves, whatever the data says")
    void flagOffMeansNoComparison() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        UUID accountId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID rootId = UUID.randomUUID();
        UUID wsScope = ShadowAuthz.deriveScopeId(TargetKind.WORKSPACE, workspaceId);
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, created_at) "
                + "values (?, null, 'PLATFORM', 'P', 'p', ?, 0, 'ACTIVE', now())", rootId, rootId.toString());
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, created_at) "
                + "values (?, ?, 'GROUP', 'W', 'w', ?, 1, 'ACTIVE', now())",
                wsScope, rootId, rootId + "/" + wsScope);
        jdbc.update("insert into principals (id, kind, tenant_id, display_name, status, created_at) "
                + "values (?, 'HUMAN', null, 'x', 'ACTIVE', now())", accountId);
        jdbc.update("insert into grants (id, principal_id, scope_id, role, source, created_at) "
                + "values (?, ?, ?, 'ADMIN', 'DIRECT', now())", UUID.randomUUID(), accountId, wsScope);

        Outcome out = shadow.compare("workspace.manage", accountId, TargetKind.WORKSPACE,
                workspaceId, Role.ADMIN, true);

        assertThat(out).as("a fixture that would AGREE still gets no comparison").isEqualTo(Outcome.NOT_COMPARABLE);
        assertThat(meters.counter("pointsman.shadow.authz.comparisons", "outcome", "agree").count()).isZero();
        assertThat(meters.counter("pointsman.shadow.authz.comparisons", "outcome", "not_comparable").count())
                .as("flag-off is a silent no-op, not a counted outcome").isZero();
    }
}
