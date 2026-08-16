package dev.pointsman.gateway.guardrail.settings;

import org.springframework.data.jpa.repository.JpaRepository;

/** DB-truth for guardrail cheap facets (P5b). Empty table = pure boot behavior. */
public interface GuardrailSettingRepository extends JpaRepository<GuardrailSetting, String> {
}
