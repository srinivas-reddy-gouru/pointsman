package io.illg.gateway.registry.admin;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Control-plane write shape for one model row ({@code POST}/{@code PUT /admin/registry/models}). */
public record RegistryModelRequest(
        String providerName,
        String modelId,
        List<String> aliases,
        BigDecimal inputPer1k,
        BigDecimal outputPer1k,
        Integer contextWindow,
        Integer maxOutput,
        Map<String, Object> capabilities,
        String fallbackModel,
        List<String> routingPatterns,
        boolean enabled,
        Instant deprecatedAt,
        List<String> tags) {
}
