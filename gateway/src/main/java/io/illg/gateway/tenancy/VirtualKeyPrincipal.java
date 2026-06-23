package io.illg.gateway.tenancy;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * The authenticated identity behind a data-plane ({@code /v1/**}) request: an immutable snapshot of
 * the {@link VirtualKey} that authenticated it, plus the per-key scope the gateway enforces.
 *
 * <p>It is a detached value object (not the JPA entity) so it can be cached, stored in the Spring
 * {@code SecurityContext}, and read on the request thread without a live persistence session. The
 * {@code tenantId} is the entity's UUID rendered as a string — the exact value used as the cache
 * namespace prefix and the MDC {@code tenantId}.
 */
public record VirtualKeyPrincipal(
        String tenantId,
        UUID keyId,
        String keyPrefix,
        List<String> allowedModels,
        BigDecimal budgetUsd,
        BudgetReset budgetReset,
        Integer rateLimitRpm,
        Integer rateLimitTpm
) {
    /** Sentinel tenant for keyless (no-auth) traffic — a real UUID so the existing columns work unchanged. */
    public static final UUID ANON_TENANT_ID = UUID.fromString("00000000-0000-0000-0000-0000000a0000");
    /** Sentinel key id under which keyless usage and budgets accumulate. */
    public static final UUID ANON_KEY_ID = UUID.fromString("00000000-0000-0000-0000-0000000a0001");

    /**
     * Builds the shared default identity for no-auth mode (the "anonymous consumer"), with limits from
     * the {@code default-key} config. A {@code null} config yields an unrestricted default key — every
     * request is still recorded (so instance/per-model budgets accumulate), just uncapped per-key.
     */
    public static VirtualKeyPrincipal anon(AuthProperties.DefaultKey config) {
        return new VirtualKeyPrincipal(
                ANON_TENANT_ID.toString(),
                ANON_KEY_ID,
                "_anon",
                config == null || config.allowedModels() == null ? List.of() : List.copyOf(config.allowedModels()),
                config == null ? null : config.budgetUsd(),
                config == null || config.budgetReset() == null ? BudgetReset.MONTHLY : config.budgetReset(),
                config == null ? null : config.rateLimitRpm(),
                config == null ? null : config.rateLimitTpm());
    }

    public static VirtualKeyPrincipal from(VirtualKey key) {
        return new VirtualKeyPrincipal(
                key.getTenantId().toString(),
                key.getId(),
                key.getKeyPrefix(),
                List.copyOf(key.getAllowedModels()),
                key.getBudgetUsd(),
                key.getBudgetReset(),
                key.getRateLimitRpm(),
                key.getRateLimitTpm());
    }

    /** Whether this key may call {@code model}: an empty allow-list means "all models". */
    public boolean allowsModel(String model) {
        return allowedModels.isEmpty() || allowedModels.contains(model);
    }
}
