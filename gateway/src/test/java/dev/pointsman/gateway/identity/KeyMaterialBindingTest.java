package dev.pointsman.gateway.identity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The two settings a gateway cannot guess - the key-hash pepper and the key environment - pinned at
 * the Spring binding, on both doors a deployment actually uses.
 *
 * <p>Both were refused before this class existed, but only at the constructor. The link from
 * "the operator left it out" to that refusal is the default on the {@code @Value}: change the
 * pepper's {@code :} to {@code :dev-pepper} and every key in a deployment that forgot the variable
 * hashes under a silent default; change the environment's back to {@code :test} - which is what it
 * was - and a production gateway that omitted the variable mints test-marked keys. Neither change
 * failed a test. Both fail this one.
 *
 * <p>Two doors, because they behave differently and both matter. ABSENT is the bare-JVM and
 * Kubernetes-manifest door: the property is simply not there and the default applies. PRESENT AND
 * EMPTY is the compose door: {@code docker/.env.example} ships {@code POINTSMAN_KEY_ENVIRONMENT=}
 * with nothing after it, so a copied file hands the property over present and empty, and a default
 * never applies. The
 * refusal has to fire on both. Same lightweight runner as {@code HostedEmbedderBindingTest}: no
 * Boot application, so the estate's boot count does not move.
 */
class KeyMaterialBindingTest {

    private static ApplicationContextRunner runner(String... properties) {
        return new ApplicationContextRunner()
                .withUserConfiguration(ApiKeyFactory.class, KeyFormat.class)
                .withPropertyValues(properties);
    }

    private static String causes(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c.getMessage()).append(" | ");
        }
        return sb.toString();
    }

    @Test
    @DisplayName("pepper ABSENT: refused, naming the property and the variable")
    void anAbsentPepperRefuses() {
        runner("pointsman.auth.key-environment=test").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(causes(ctx.getStartupFailure()))
                    .contains("pointsman.auth.pepper").contains("POINTSMAN_AUTH_PEPPER");
        });
    }

    @Test
    @DisplayName("pepper PRESENT AND EMPTY (the compose door): refused the same way")
    void anEmptyPepperRefuses() {
        runner("pointsman.auth.key-environment=test", "pointsman.auth.pepper=").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(causes(ctx.getStartupFailure())).contains("pointsman.auth.pepper");
        });
    }

    @Test
    @DisplayName("key-environment ABSENT (the bare-JVM door): refused, and the message says what a guess would cost")
    void anAbsentEnvironmentRefuses() {
        runner("pointsman.auth.pepper=test-pepper-not-a-secret").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(causes(ctx.getStartupFailure()))
                    .contains("pointsman.auth.key-environment")
                    .contains("POINTSMAN_KEY_ENVIRONMENT")
                    .contains("test-marked keys");
        });
    }

    @Test
    @DisplayName("key-environment PRESENT AND EMPTY (the compose door): refused")
    void anEmptyEnvironmentRefuses() {
        runner("pointsman.auth.pepper=test-pepper-not-a-secret", "pointsman.auth.key-environment=")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(causes(ctx.getStartupFailure())).contains("pointsman.auth.key-environment");
                });
    }

    @Test
    @DisplayName("both set: the context starts and the format carries the declared environment")
    void bothSetBind() {
        runner("pointsman.auth.pepper=test-pepper-not-a-secret", "pointsman.auth.key-environment=live")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(KeyFormat.class).environment()).isEqualTo("live");
                    assertThat(ctx.getBean(ApiKeyFactory.class)).isNotNull();
                });
    }
}
