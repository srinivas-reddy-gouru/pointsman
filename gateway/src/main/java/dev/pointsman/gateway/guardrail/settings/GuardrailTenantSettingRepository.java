package dev.pointsman.gateway.guardrail.settings;

import org.springframework.data.jpa.repository.JpaRepository;

/** DB-truth for per-org guardrail overrides (P5c). Empty table = pure global (P5b) behavior. */
public interface GuardrailTenantSettingRepository
        extends JpaRepository<GuardrailTenantSetting, GuardrailTenantSetting.Key> {
}
