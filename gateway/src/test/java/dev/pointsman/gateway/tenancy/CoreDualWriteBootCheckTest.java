package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.core.store.CoreProjector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-3b: the boot assertion, both directions. A context that carries the check but cannot
 * resolve the projector REFUSES TO START - the listener's silent-inert degradation is a
 * property of test slices only, and this is what makes that a guarantee instead of a comment.
 * The healthy direction pins that the check itself never blocks a correctly wired boot.
 */
class CoreDualWriteBootCheckTest {

    @Test
    @DisplayName("projector unavailable: startup fails loudly, naming the silent-dual-write hazard")
    void missingProjectorFailsBoot() {
        new ApplicationContextRunner()
                .withBean(CoreDualWriteBootCheck.class)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("CoreProjector is unavailable");
                });
    }

    @Test
    @DisplayName("projector present: the check is invisible to a healthy boot")
    void presentProjectorBootsClean() {
        new ApplicationContextRunner()
                .withBean(JdbcTemplate.class,
                        () -> new JdbcTemplate(new SimpleDriverDataSource()))   // never queried
                .withBean(CoreProjector.class)
                .withBean(CoreDualWriteBootCheck.class)
                .run(context -> assertThat(context).hasNotFailed());
    }
}
