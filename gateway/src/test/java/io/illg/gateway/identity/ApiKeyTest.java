package io.illg.gateway.identity;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link ApiKey}'s active/allow-list logic (ported from the legacy VirtualKey scope tests). */
class ApiKeyTest {

    @Test
    void activeAndModelScopeLogic() {
        ApiKey unrestricted = new ApiKey("h", "p");
        assertThat(unrestricted.isActive(Instant.now())).isTrue();
        assertThat(unrestricted.allowsModel("anything")).isTrue();

        ApiKey scoped = new ApiKey("h2", "p2");
        scoped.setAllowedModels(List.of("gpt-4o-mini"));
        assertThat(scoped.allowsModel("gpt-4o-mini")).isTrue();
        assertThat(scoped.allowsModel("gpt-4o")).isFalse();

        ApiKey revoked = new ApiKey("h3", "p3");
        revoked.setStatus(KeyStatus.REVOKED);
        assertThat(revoked.isActive(Instant.now())).isFalse();

        ApiKey suspended = new ApiKey("h4", "p4");
        suspended.setStatus(KeyStatus.SUSPENDED);
        assertThat(suspended.isActive(Instant.now())).isFalse();

        ApiKey expired = new ApiKey("h5", "p5");
        expired.setExpiresAt(Instant.now().minus(1, ChronoUnit.HOURS));
        assertThat(expired.isActive(Instant.now())).isFalse();
    }
}
