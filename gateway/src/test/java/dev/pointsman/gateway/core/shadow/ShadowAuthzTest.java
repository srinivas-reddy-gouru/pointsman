package dev.pointsman.gateway.core.shadow;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.Outcome;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-2b: the comparator's three outcomes, each CONSTRUCTED rather than incidental. The H2
 * fast suite never runs V25 (no Flyway), so the new-model tables start empty here - which is
 * exactly the world where NOT_COMPARABLE is real - and the fixture builds new-model rows at
 * the DERIVED ids (V25's md5 scheme, recomputed by the comparator) to construct AGREE and
 * DISAGREE deliberately.
 */
@SpringBootTest
@ActiveProfiles("test")
class ShadowAuthzTest {

    @Autowired ShadowAuthz shadow;
    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;
    ListAppender<ILoggingEvent> logs;

    UUID accountId;      // old-world account id = principal id
    UUID workspaceId;    // old-world app id; scope id is derived
    UUID rootId;
    UUID tenantScopeId;
    UUID workspaceScopeId;

    @BeforeEach
    void newWorldFixture() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        jdbc.update("delete from scopes");

        accountId = UUID.randomUUID();
        workspaceId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        rootId = UUID.randomUUID();
        tenantScopeId = ShadowAuthz.deriveScopeId(TargetKind.ORG, orgId);
        workspaceScopeId = ShadowAuthz.deriveScopeId(TargetKind.WORKSPACE, workspaceId);

        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, created_at) "
                + "values (?, null, 'PLATFORM', 'Platform', 'platform', ?, 0, 'ACTIVE', now())",
                rootId, rootId.toString());
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, created_at) "
                + "values (?, ?, 'TENANT', 'T', 't', ?, 1, 'ACTIVE', now())",
                tenantScopeId, rootId, rootId + "/" + tenantScopeId);
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, created_at) "
                + "values (?, ?, 'GROUP', 'W', 'w', ?, 2, 'ACTIVE', now())",
                workspaceScopeId, tenantScopeId, rootId + "/" + tenantScopeId + "/" + workspaceScopeId);
        jdbc.update("insert into principals (id, kind, tenant_id, display_name, status, created_at) "
                + "values (?, 'HUMAN', ?, 'raj', 'ACTIVE', now())", accountId, tenantScopeId);

        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(ShadowAuthz.class)).addAppender(logs);
    }

    @AfterEach
    void detach() {
        ((Logger) LoggerFactory.getLogger(ShadowAuthz.class)).detachAppender(logs);
    }

    private void grant(String role) {
        jdbc.update("insert into grants (id, principal_id, scope_id, role, source, created_at) "
                + "values (?, ?, ?, ?, 'DIRECT', now())",
                UUID.randomUUID(), accountId, workspaceScopeId, role);
    }

    @Test
    @DisplayName("AGREE when both models allow, and when both deny")
    void agreeBothWays() {
        grant("ADMIN");
        assertThat(shadow.compare("workspace.manage", accountId, TargetKind.WORKSPACE, workspaceId,
                dev.pointsman.gateway.core.grant.Role.ADMIN, true)).isEqualTo(Outcome.AGREE);
        assertThat(shadow.compare("workspace.owner-only", accountId, TargetKind.WORKSPACE, workspaceId,
                dev.pointsman.gateway.core.grant.Role.OWNER, false)).isEqualTo(Outcome.AGREE);
    }

    @Test
    @DisplayName("DISAGREE when the models differ, recorded with enough context to act on")
    void disagreeRecordedWithContext() {
        // no grant in the new model: old said allow, new says deny
        assertThat(shadow.compare("workspace.use", accountId, TargetKind.WORKSPACE, workspaceId,
                dev.pointsman.gateway.core.grant.Role.DEVELOPER, true)).isEqualTo(Outcome.DISAGREE);
        assertThat(logs.list).anySatisfy(e -> {
            assertThat(e.getFormattedMessage()).contains("DISAGREE");
            assertThat(e.getFormattedMessage()).contains("workspace.use");
            assertThat(e.getFormattedMessage()).contains(accountId.toString());
            assertThat(e.getFormattedMessage()).contains(workspaceScopeId.toString());
            assertThat(e.getFormattedMessage()).contains("DEVELOPER");
            assertThat(e.getFormattedMessage()).contains("old=true");
            assertThat(e.getFormattedMessage()).contains("new=false");
        });
    }

    @Test
    @DisplayName("NOT_COMPARABLE when the new model has no data for the principal or the scope")
    void notComparableWhenNoData() {
        assertThat(shadow.compare("workspace.visible", UUID.randomUUID(), TargetKind.WORKSPACE,
                workspaceId, dev.pointsman.gateway.core.grant.Role.VIEWER, true))
                .as("a runtime-created account the projection never saw")
                .isEqualTo(Outcome.NOT_COMPARABLE);
        assertThat(shadow.compare("workspace.visible", accountId, TargetKind.WORKSPACE,
                UUID.randomUUID(), dev.pointsman.gateway.core.grant.Role.VIEWER, true))
                .as("a workspace with no projected scope")
                .isEqualTo(Outcome.NOT_COMPARABLE);
    }

    @Test
    @DisplayName("agreements are counted, never logged individually")
    void agreementsNotIndividuallyLogged() {
        grant("ADMIN");
        shadow.compare("workspace.manage", accountId, TargetKind.WORKSPACE, workspaceId,
                dev.pointsman.gateway.core.grant.Role.ADMIN, true);
        assertThat(logs.list)
                .as("an AGREE produces no per-call log line")
                .noneSatisfy(e -> assertThat(e.getFormattedMessage()).contains("AGREE"));
    }
}
