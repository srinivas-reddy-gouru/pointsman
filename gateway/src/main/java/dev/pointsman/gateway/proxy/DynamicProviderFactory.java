package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.DynamicProviderSource;
import dev.pointsman.gateway.routing.LlmProvider;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hands out the {@link OpenAiCompatibleProvider} for any snapshot provider whose
 * {@code adapter_type} is {@code openai_compatible} — the bridge the router uses (commit 4) when no
 * code-backed bean carries the name. Instances are thin per-name facades (the ChatModel lifecycle
 * lives in {@link DynamicChatModelCache}); it also relays every snapshot swap to the cache's sweep,
 * so a removed/disabled/changed provider's HTTP pool is closed promptly, not on next traffic.
 */
@Component
public class DynamicProviderFactory implements DynamicProviderSource {

    static final String OPENAI_COMPATIBLE = "openai_compatible";

    private final ModelRegistry registry;
    private final DynamicChatModelCache chatModels;
    private final ProviderExceptionMapper exceptionMapper;
    private final ConcurrentHashMap<String, OpenAiCompatibleProvider> adapters = new ConcurrentHashMap<>();

    public DynamicProviderFactory(ModelRegistry registry, DynamicChatModelCache chatModels,
                                  ProviderExceptionMapper exceptionMapper) {
        this.registry = registry;
        this.chatModels = chatModels;
        this.exceptionMapper = exceptionMapper;
        registry.addSwapListener(this::onSnapshotSwap);
    }

    /** The dynamic adapter for {@code name}, if the snapshot declares it openai_compatible. */
    @Override
    public Optional<LlmProvider> forName(String name) {
        RegistrySnapshot snap = registry.snapshot();
        RegistrySnapshot.ProviderEntry entry = snap == null ? null
                : name == null ? null : snap.providers().get(name);
        if (entry == null || !OPENAI_COMPATIBLE.equals(entry.adapterType())) {
            return Optional.empty();
        }
        return Optional.of(adapters.computeIfAbsent(name,
                n -> new OpenAiCompatibleProvider(n, registry, chatModels, exceptionMapper)));
    }

    private void onSnapshotSwap() {
        RegistrySnapshot snap = registry.snapshot();
        chatModels.sweep(snap);
        if (snap != null) {
            adapters.keySet().removeIf(name -> !snap.providers().containsKey(name));
        }
    }
}
