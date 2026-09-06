package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.EmbeddingsRequest;
import dev.pointsman.gateway.api.dto.EmbeddingsResponse;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.exception.strategy.GoogleErrorGrammarStrategy;
import dev.pointsman.gateway.routing.ModelRouter;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.QuirkSet;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.EmbeddingProvider;
import dev.pointsman.gateway.routing.LlmProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.chat.model.ChatResponse;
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
 *
 * <p>The embeddings verb ({@link EmbeddingProvider#embed}) is served from the SAME cache entry
 * as chat: the entry's embedding model is built on the entry's own {@code OpenAiApi}, so a row
 * gets one connection stack for both verbs. Whether the vendor behind a row actually serves
 * {@code /v1/embeddings} is the vendor's business, surfaced as the vendor's own error through
 * the same mapping as chat.
 */
public class OpenAiCompatibleProvider implements LlmProvider, EmbeddingProvider {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleProvider.class);

    /** Quirk-selected (errorGrammar: google) — never name-selected; stateless, shared. */
    private static final GoogleErrorGrammarStrategy GOOGLE_GRAMMAR = new GoogleErrorGrammarStrategy();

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
        DynamicChatModelCache.Entry entry = resolveEntry();
        QuirkSet quirks = entry.quirks();
        try {
            ChatResponse aiResponse = entry.chatModel()
                    .call(OpenAiDtoMapper.buildPrompt(req, quirks, false));
            // Sync reasoning is wire-captured (Spring AI 1.1.0 only maps it for streams); attach
            // only when the quirk AND the opt-in agree — otherwise the capture is discarded.
            String reasoning = attachReasoning(quirks) ? ReasoningWireCapture.take() : null;
            return OpenAiDtoMapper.mapResponse(aiResponse, req.model(), reasoning,
                    quirks.reasoningTokens());
        } catch (GatewayException ge) {
            throw ge;
        } catch (Exception ex) {
            throw mapError(quirks, req.model(), ex);
        } finally {
            ReasoningWireCapture.clear();
        }
    }

    @Override
    public Flux<ChatChunk> stream(ChatCompletionRequest req) {
        log.debug("dynamic stream call provider={} model={}", providerName, req.model());
        String chunkId = OpenAiDtoMapper.generateId();
        long created = Instant.now().getEpochSecond();
        DynamicChatModelCache.Entry entry;
        try {
            entry = resolveEntry();
        } catch (GatewayException ge) {
            return Flux.error(ge);
        }
        QuirkSet quirks = entry.quirks();
        // Resolved HERE, on the request thread, where MDC is populated — the mapping lambdas
        // below run on netty threads and must capture the decision, not re-read MDC.
        boolean attachReasoning = attachReasoning(quirks);
        return entry.chatModel().stream(OpenAiDtoMapper.buildPrompt(req, quirks, true))
                .map(aiChunk -> OpenAiDtoMapper.mapChunk(aiChunk, req.model(), chunkId, created,
                        attachReasoning, quirks.reasoningTokens()))
                .onErrorMap(ex -> !(ex instanceof GatewayException),
                        ex -> mapError(quirks, req.model(), ex))
                .doOnError(ex -> log.error("dynamic streaming error provider={} model={}",
                        providerName, req.model(), ex));
    }

    @Override
    public EmbeddingsResponse embed(EmbeddingsRequest req) {
        log.debug("dynamic embed call provider={} model={} inputs={}", providerName, req.model(),
                req.inputs().size());
        DynamicChatModelCache.Entry entry = resolveEntry();
        QuirkSet quirks = entry.quirks();
        try {
            var aiResponse = entry.embeddingModel().call(
                    EmbeddingDtoMapper.springAiRequest(req, EmbeddingDtoMapper.openAiOptions(req)));
            return EmbeddingDtoMapper.mapResponse(aiResponse, req.model());
        } catch (GatewayException ge) {
            throw ge;
        } catch (Exception ex) {
            throw mapError(quirks, req.model(), ex);
        }
    }

    /**
     * The current row's cache entry (ChatModel + quirks) — rebuilt by the cache on any row change.
     * A missing/disabled row or a failed build (unresolvable credential, unknown quirk) surfaces as
     * provider-unavailable: typed, loud, chain-advancing — never a silent null-key call upstream.
     */
    private DynamicChatModelCache.Entry resolveEntry() {
        RegistrySnapshot snap = registry.snapshot();
        RegistrySnapshot.ProviderEntry entry = snap == null ? null : snap.providers().get(providerName);
        if (entry == null || !entry.enabled()) {
            throw new ProviderUnavailableException(providerName, null,
                    new IllegalStateException("provider row " + (entry == null ? "missing" : "disabled")
                            + " in the registry snapshot"));
        }
        try {
            // Arc G: the outbound key the router selected for THIS attempt, riding MDC because the
            // adapter resolves on the request thread (the same reason the reasoning quirk does).
            // Absent - a provider expressing no credentials, or a fixture with no router - resolves
            // the pool's first member, which for a pool of one is exactly what it always was.
            String selected = org.slf4j.MDC.get(
                    dev.pointsman.gateway.routing.ModelRouter.PROVIDER_CREDENTIAL);
            RegistrySnapshot.ProviderCredential member = selected == null ? null
                    : entry.providerCredentials().stream()
                            .filter(c -> c.id() != null && c.id().toString().equals(selected))
                            .findFirst().orElse(null);
            return member == null ? chatModels.ensureEntry(entry)
                                  : chatModels.ensureEntry(entry, member);
        } catch (IllegalStateException buildFailure) {
            // Unresolvable credential / unknown quirk / cache bound — provider-unhealthy,
            // feeds the commit-4 probe.
            throw new ProviderUnavailableException(providerName, null, buildFailure);
        }
    }

    /**
     * The reasoningField policy, resolved: the provider sends {@code reasoning_content} (quirk)
     * AND this request opted in ({@code X-Include-Reasoning: true} riding MDC). Default: DROP —
     * strict OpenAI compliance.
     */
    private static boolean attachReasoning(QuirkSet quirks) {
        return quirks.reasoningField() == QuirkSet.ReasoningField.REASONING_CONTENT
                && "true".equalsIgnoreCase(MDC.get(ModelRouter.INCLUDE_REASONING));
    }

    /** errorGrammar quirk → dialect strategy; the default is today's generic mapping, unchanged. */
    private GatewayException mapError(QuirkSet quirks, String model, Throwable ex) {
        return quirks.errorGrammar() == QuirkSet.ErrorGrammar.GOOGLE
                ? GOOGLE_GRAMMAR.map(providerName, model, ex)
                : exceptionMapper.map(providerName, model, ex);
    }
}
