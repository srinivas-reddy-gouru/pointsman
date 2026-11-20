package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.core.store.CoreProjector;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CORE-3a's TRANSACTIONAL RULING, pinned: the dual-write joins the old write's transaction,
 * so a projector that genuinely fails takes the old write down WITH it - no old-world row is
 * ever committed unprojected. A @Primary projector that throws on every projection stands in
 * for the genuine failure (constraint violation, connectivity); the assertion is on the OLD
 * table: the organization row must not exist after the failed commit.
 *
 * <p>Mutation partner: swallow the projection failure in CoreDualWriteListener.created
 * (try/catch around the projector call) and this class reddens - the listener deliberately
 * has no double wall, unlike the shadow, because a silently unprojected row is the one
 * outcome the ruling forbids.
 */
@DataJpaTest
@ActiveProfiles("test")
@Import(CoreDualWriteListener.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CoreDualWriteAtomicityTest {

    @TestConfiguration
    static class BrokenProjector {
        @Bean
        @Primary
        CoreProjector brokenCoreProjector() {
            return new CoreProjector(null) {
                @Override
                public void ensureRoot(Instant at) {
                    throw new IllegalStateException("core store unavailable");
                }

                @Override
                public void projectOrganization(UUID orgId, String name, String status, Instant at) {
                    throw new IllegalStateException("core store unavailable");
                }
            };
        }
    }

    @Autowired OrganizationRepository orgs;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager txManager;

    JdbcTemplate jdbc;
    TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(txManager);
    }

    @Test
    @DisplayName("a projector failure fails the commit and rolls the old-world write back with it")
    void projectorFailureRollsBackOldWrite() {
        assertThatThrownBy(() ->
                tx.execute(s -> orgs.save(new Organization("Doomed Org")).getId()))
                .hasMessageContaining("core store unavailable");

        assertThat(jdbc.queryForObject(
                "select count(*) from organizations where name = 'Doomed Org'", Integer.class))
                .isZero();
    }
}
