package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The context's new nullable path component. Nothing reads it; what has to hold is that the
 * FOUR-ARGUMENT form still exists and yields null, because that is what keeps all 28 existing
 * test construction sites compiling and honest, and the five-argument form carries what it is
 * given.
 */
class GuardrailContextPathTest {

    @Test
    @DisplayName("the four-argument form still compiles and yields a NULL path")
    void fourArgFormYieldsNullPath() {
        var ctx = new GuardrailContext(Stage.INPUT, null, null, "org-123");

        assertThat(ctx.scopePath())
                .as("null means resolve by tenantId, the way every request does today")
                .isNull();
        assertThat(ctx.tenantId()).isEqualTo("org-123");
        assertThat(ctx.stage()).isEqualTo(Stage.INPUT);
    }

    @Test
    @DisplayName("the five-argument form carries the path it was given, alongside the string")
    void fiveArgFormCarriesThePath() {
        ScopePath path = new ScopePath(List.of(
                new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.TENANT),
                new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.PLATFORM)));

        var ctx = new GuardrailContext(Stage.OUTPUT, null, null, "org-123", path);

        assertThat(ctx.scopePath()).isSameAs(path);
        assertThat(ctx.tenantId())
                .as("the string rides ALONGSIDE the path - it cannot be recovered from it")
                .isEqualTo("org-123");
    }
}
