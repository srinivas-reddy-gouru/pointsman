package io.illg.gateway.guardrail.settings;

import java.util.Map;
import java.util.UUID;

/**
 * Test fixture: tenant rows AS A REAL INSERT PRODUCES THEM - with the V27 scope filled in.
 *
 * <p>Unit fixtures mock the repository, so {@code @PrePersist} never runs and a bare-constructed
 * row has a null {@code scope_id}. Such a row lands in the organisation map and NOT the scope map
 * (the countable-gap rule), so a path walk over it silently finds nothing - and a pin asserting
 * "path and string resolve identically" would pass by comparing a real lookup against an empty
 * one, proving nothing. This helper does what the insert hook does, so unit rows carry the same
 * scope a persisted row would.
 */
public final class TenantRowFixtures {

    private TenantRowFixtures() { }

    public static GuardrailTenantSetting scopedRow(UUID orgId, String rule, boolean enabled,
                                                   String mode, Map<String, Object> params) {
        GuardrailTenantSetting row = new GuardrailTenantSetting(orgId, rule, enabled, mode, params);
        row.deriveScope();   // exactly what @PrePersist does on a real insert
        return row;
    }
}
