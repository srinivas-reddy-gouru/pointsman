package dev.pointsman.gateway.routing.jev;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Explicit per-process bounds. Enabling is also an operator data-export opt-in. */
@ConfigurationProperties("pointsman.jev")
public record JevProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("https://api.typesafe.ai/v1/systemone") URI endpoint,
        @DefaultValue("jev-1.13.0") String model,
        @DefaultValue("") String apiKey,
        @DefaultValue("750") int timeoutMs,
        @DefaultValue("250") int connectTimeoutMs,
        @DefaultValue("4") int maxConcurrent,
        @DefaultValue("600") int requestsPerMinute,
        @DefaultValue("10000") long maxCallsPerProcess,
        @DefaultValue("5") int breakerFailures,
        @DefaultValue("10000") int breakerOpenMs,
        @DefaultValue("8000") int maxInputCharacters,
        @DefaultValue("32") int maxMessages,
        @DefaultValue("16384") int maxRequestBytes,
        @DefaultValue("16384") int maxResponseBytes,
        @DefaultValue("0.8") double minimumConfidence,
        @DefaultValue("0.000001") double probabilityTolerance,
        Set<String> allowedTenants,
        Map<String, List<String>> taskModels) {

    public JevProperties {
        allowedTenants = allowedTenants == null ? Set.of() : Set.copyOf(allowedTenants);
        taskModels = taskModels == null ? Map.of() : taskModels.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> List.copyOf(e.getValue())));
        if (endpoint == null || !"https".equals(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getFragment() != null || endpoint.getQuery() != null) {
            throw new IllegalArgumentException("Jev endpoint must be HTTPS without credentials, query or fragment");
        }
        if (model == null || !model.matches("jev-[0-9]+\\.[0-9]+\\.[0-9]+")) {
            throw new IllegalArgumentException("Jev requires a pinned model version");
        }
        if (timeoutMs < 1 || connectTimeoutMs < 1 || connectTimeoutMs > timeoutMs || maxConcurrent < 1
                || requestsPerMinute < 1 || maxCallsPerProcess < 1 || breakerFailures < 1 || breakerOpenMs < 1
                || maxInputCharacters < 1 || maxMessages < 1 || maxRequestBytes < 1 || maxResponseBytes < 1
                || !Double.isFinite(minimumConfidence) || minimumConfidence < 0 || minimumConfidence > 1
                || !Double.isFinite(probabilityTolerance) || probabilityTolerance <= 0 || probabilityTolerance >= 0.01) {
            throw new IllegalArgumentException("Invalid Jev limits");
        }
        if (allowedTenants.stream().anyMatch(t -> t.isBlank() || t.equals("*"))) {
            throw new IllegalArgumentException("Jev tenants must be explicit identifiers");
        }
        if (taskModels.entrySet().stream().anyMatch(e -> !JevAssessment.TASKS.contains(e.getKey())
                || e.getKey().equals("unknown") || e.getValue().isEmpty()
                || e.getValue().stream().anyMatch(String::isBlank))) {
            throw new IllegalArgumentException("Invalid Jev task-to-model mapping");
        }
        if (enabled && (apiKey == null || apiKey.isBlank() || apiKey.contains("\n") || apiKey.contains("\r")
                || allowedTenants.isEmpty() || taskModels.isEmpty())) {
            throw new IllegalArgumentException("Enabled Jev requires credentials, allowed tenants and task mappings");
        }
    }

    @Override public String toString() {
        return "JevProperties[enabled=" + enabled + ", model=" + model + ", credentials=REDACTED]";
    }
}
