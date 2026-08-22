package dev.pointsman.gateway.core.policy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Arc B: invalid policy values cannot exist - the ScopePath discipline applied to policy.
 * The shapes refused here are the shapes the V38 CHECK constraints refuse, so the domain and
 * the schema always agree about what a well-formed row is.
 */
class PolicyValueTest {

    private static final UUID SCOPE = UUID.randomUUID();

    @Test
    @DisplayName("a SCOPE policy names nobody; a subject policy must name somebody")
    void subjectPresenceFollowsKind() {
        assertThatThrownBy(() -> new PolicyValue(UUID.randomUUID(), SCOPE, PolicySubject.SCOPE,
                UUID.randomUUID(), PolicyKey.ALLOWED_MODELS, Set.of("gpt-4o")))
                .hasMessageContaining("names nobody");
        assertThatThrownBy(() -> new PolicyValue(UUID.randomUUID(), SCOPE, PolicySubject.PRINCIPAL,
                null, PolicyKey.ALLOWED_MODELS, Set.of("gpt-4o")))
                .hasMessageContaining("subject_id is required");
        assertThatThrownBy(() -> new PolicyValue(UUID.randomUUID(), SCOPE, PolicySubject.CREDENTIAL,
                null, PolicyKey.ALLOWED_MODELS, Set.of("gpt-4o")))
                .hasMessageContaining("subject_id is required");
    }

    @Test
    @DisplayName("deny-all-by-empty-list is unrepresentable, the allowlist_empty_invalid rule")
    void emptyValueRefused() {
        assertThatThrownBy(() -> new PolicyValue(UUID.randomUUID(), SCOPE, PolicySubject.SCOPE,
                null, PolicyKey.ALLOWED_MODELS, Set.of()))
                .hasMessageContaining("non-empty");
        assertThatThrownBy(() -> new PolicyValue(UUID.randomUUID(), SCOPE, PolicySubject.SCOPE,
                null, PolicyKey.ALLOWED_MODELS, Set.of("gpt-4o", " ")))
                .hasMessageContaining("blank");
    }

    @Test
    @DisplayName("the vocabularies are closed and reject unknown spellings loudly")
    void vocabulariesClosed() {
        assertThatThrownBy(() -> PolicyKey.fromWire("allowed_regions"))
                .hasMessageContaining("not in the policy key vocabulary");
        assertThatThrownBy(() -> PolicySubject.fromWire("TEAM"))
                .hasMessageContaining("not a policy subject kind");
        assertThat(PolicyKey.fromWire("allowed_models")).isEqualTo(PolicyKey.ALLOWED_MODELS);
        assertThat(PolicySubject.fromWire("credential")).isEqualTo(PolicySubject.CREDENTIAL);
    }
}
