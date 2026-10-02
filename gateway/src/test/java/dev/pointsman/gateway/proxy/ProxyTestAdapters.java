package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.registry.ModelRegistry;

import java.util.List;

/** Test-side factory: the real row-backed adapter for tests outside this package (its constructor stays package-private). */
public final class ProxyTestAdapters {

    private ProxyTestAdapters() {
    }

    public static OpenAiCompatibleProvider openAiCompatible(String providerName, ModelRegistry registry,
                                                            DynamicChatModelCache cache) {
        return new OpenAiCompatibleProvider(providerName, registry, cache, new ProviderExceptionMapper(List.of()));
    }
}
