package io.illg.gateway.proxy;

import io.illg.gateway.api.dto.ChatChunk;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.exception.GatewayException;
import io.illg.gateway.exception.ProviderExceptionMapper;
import io.illg.gateway.exception.ProviderUnavailableException;
import io.illg.gateway.registry.ModelRegistry;
import io.illg.gateway.registry.RegistrySnapshot;
import io.illg.gateway.routing.LlmProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.openai.OpenAiChatModel;
import reactor.core.publisher.Flux;

import java.time.Instant;

/**
 * THE generic adapter (design §9): one class serving every OpenAI-compatible vendor, parameterized
 * entirely by a {@code providers} row read from the registry snapshot — a new provider is a
 * database row, not a Java class. Instances are thin, one per provider <em>name</em>; the heavy
 * lifting (ChatModel + HTTP infrastructure lifecycle) lives in {@link DynamicChatModelCache}, which
 * rebuilds on any row change and closes what it replaces.
 *
 * <p>The DTO ⇄ Spring AI translation is {@link OpenAiDtoMapper} — byte-identical behavior with the
 * code-backed OpenAI bean. Errors map through the shared {@link ProviderExceptionMapper}
 * (GenericExceptionStrategy until a vendor proves a genuinely different grammar — design §9).
 *
 * <p><b>No vendor-name branching, ever</b> — vendor differences are quirks flags on the row
 * (commit 3) or a code adapter (rung 5). This class must never learn a vendor's name.
 */
public class OpenAiCompatibleProvider implements LlmProvider {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleProvider.class);

    private final String providerName;
    private final ModelRegistry registry;
    private final DynamicChatModelCache chatModels;
    private final ProviderExceptionMapper exceptionMapper;

    OpenAiCompatibleProvider(String providerName, ModelRegistry registry,
                             DynamicChatModelCache chatModels, ProviderExceptionMapper exceptionMapper) {
        this.providerName = providerName;
        this.registry = registry;
        this.chatModels = chatModels;
        this.exceptionMapper = exceptionMapper;
    }

    @Override
    public String name() {
        return providerName;
    }

    /** A dynamic provider serves exactly the models the registry binds to it — no prefix guessing. */
    @Override
    public boolean supports(String model) {
        if (model == null) {
            return false;
        }
        RegistrySnapshot snap = registry.snapshot();
        if (snap == null) {
            return false;
        }
        RegistrySnapshot.ModelEntry entry = snap.entry(model);
        return entry != null && providerName.equals(entry.provider());
    }

    @Override
    public ChatCompletionResponse complete(ChatCompletionRequest req) {
        log.debug("dynamic sync call provider={} model={}", providerName, req.model());
        try {
            ChatResponse aiResponse = chatModel().call(OpenAiDtoMapper.buildPrompt(req));
            return OpenAiDtoMapper.mapResponse(aiResponse, req.model());
        } catch (GatewayException ge) {
            throw ge;
        } catch (Exception ex) {
            throw exceptionMapper.map(providerName, req.model(), ex);
        }
    }

    @Override
    public Flux<ChatChunk> stream(ChatCompletionRequest req) {
        log.debug("dynamic stream call provider={} model={}", providerName, req.model());
        String chunkId = OpenAiDtoMapper.generateId();
        long created = Instant.now().getEpochSecond();
        OpenAiChatModel model;
        try {
            model = chatModel();
        } catch (GatewayException ge) {
            return Flux.error(ge);
        }
        return model.stream(OpenAiDtoMapper.buildPrompt(req))
                .map(aiChunk -> OpenAiDtoMapper.mapChunk(aiChunk, req.model(), chunkId, created))
                .onErrorMap(ex -> !(ex instanceof GatewayException),
                        ex -> exceptionMapper.map(providerName, req.model(), ex))
                .doOnError(ex -> log.error("dynamic streaming error provider={} model={}",
                        providerName, req.model(), ex));
    }

    /**
     * The current row's ChatModel — rebuilt by the cache on any row change. A missing/disabled row
     * or a failed build (unresolvable credential) surfaces as provider-unavailable: typed, loud,
     * chain-advancing — never a silent null-key call upstream.
     */
    private OpenAiChatModel chatModel() {
        RegistrySnapshot snap = registry.snapshot();
        RegistrySnapshot.ProviderEntry entry = snap == null ? null : snap.providers().get(providerName);
        if (entry == null || !entry.enabled()) {
            throw new ProviderUnavailableException(providerName, null,
                    new IllegalStateException("provider row " + (entry == null ? "missing" : "disabled")
                            + " in the registry snapshot"));
        }
        try {
            return chatModels.chatModelFor(entry);
        } catch (IllegalStateException buildFailure) {
            // Unresolvable credential / cache bound — provider-unhealthy, feeds the commit-4 probe.
            throw new ProviderUnavailableException(providerName, null, buildFailure);
        }
    }
}
