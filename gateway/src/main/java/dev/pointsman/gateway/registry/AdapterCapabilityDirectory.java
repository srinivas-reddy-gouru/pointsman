package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.routing.LlmProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * The one place the write door and the registry reader ask what an adapter can honour (8.7).
 *
 * <p>A code-backed provider row's {@code adapter_type} is the adapter bean's {@link LlmProvider#name()}
 * ({@code openai}, {@code anthropic}, {@code ollama}), so the lookup is by name over the provider
 * beans. Row-backed providers ({@code openai_compatible}) have no bean of their own and resolve to
 * empty, which the callers read as unconstrained: the generic adapter maps everything a row can
 * declare. The providers are read lazily through an {@link ObjectProvider} because the reader is a
 * dependency of some adapters; a constructor-time list would be a cycle.
 */
@Component
public class AdapterCapabilityDirectory {

    private final ObjectProvider<LlmProvider> providers;

    public AdapterCapabilityDirectory(ObjectProvider<LlmProvider> providers) {
        this.providers = providers;
    }

    /** A directory that constrains nothing: every adapter type is believed. For fixtures. */
    public static AdapterCapabilityDirectory none() {
        return new AdapterCapabilityDirectory(null) {
            @Override
            public Optional<AdapterCapabilities> forAdapterType(String adapterType) {
                return Optional.empty();
            }
        };
    }

    /** A directory over an explicit list of adapters. For fixtures. */
    public static AdapterCapabilityDirectory of(List<LlmProvider> adapters) {
        return new AdapterCapabilityDirectory(null) {
            @Override
            public Optional<AdapterCapabilities> forAdapterType(String adapterType) {
                return adapters.stream().filter(p -> p.name().equals(adapterType))
                        .findFirst().map(LlmProvider::capabilities);
            }
        };
    }

    /** The adapter's own declaration for a row's {@code adapter_type}, or empty when no code
     *  adapter carries that name (a row-backed type, or a fixture without the bean). */
    public Optional<AdapterCapabilities> forAdapterType(String adapterType) {
        if (adapterType == null || providers == null) {
            return Optional.empty();
        }
        return providers.stream().filter(p -> adapterType.equals(p.name()))
                .findFirst().map(LlmProvider::capabilities);
    }

    /** The lookup as a function, for the validation context the door and the import plan share. */
    public Function<String, Optional<AdapterCapabilities>> asLookup() {
        return this::forAdapterType;
    }
}
