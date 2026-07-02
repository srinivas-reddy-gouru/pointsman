package io.illg.gateway.guardrail;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Spring Data repository for the {@link GuardrailEvent} evidence trail. */
public interface GuardrailEventRepository extends JpaRepository<GuardrailEvent, UUID> {
}
