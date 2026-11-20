package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.exception.strategy.GoogleErrorGrammarStrategy;
import dev.pointsman.gateway.routing.ModelRouter;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.QuirkSet;
import dev.pointsman.gateway.registry.RegistrySnapshot;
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
 */
public class OpenAiCompatibleProvider implements LlmProvider, dev.pointsman.gateway.routing.BindsGeneration {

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

    /**
     * TEST SEAM (campaign 73): runs at the start of every serialization, before the adapter reads the registry - the
     * window in which a reload lands after the routing and quality decision but before the request is built. A no-op
     * in production.
     */
    private static volatile Runnable beforeSerialization = () -> { };

    public static void setBeforeSerializationProbe(Runnable probe) {
        beforeSerialization = probe == null ? () -> { } : probe;
    }

    @Override
    public ChatCompletionResponse complete(ChatCompletionRequest req) {
        return complete(req, null);
    }

    @Override
    public Flux<ChatChunk> stream(ChatCompletionRequest req) {
        return stream(req, null);
    }

    /** One live read checked against the pin supplies both generation controls. */
    private record Serialization(DynamicChatModelCache.Entry entry, String effort, String thinkingMode) {
    }

    /**
     * Campaign 73 (Review 72 F2). ONE live registry read per serialization. Bound: the model row and the provider row
     * must equal the pinned snapshot's (the configuration the routing and quality decision judged); then the pinned
     * generation controls - equal to the live ones - are serialized. Any difference refuses the attempt BEFORE anything is sent
     * ({@link dev.pointsman.gateway.routing.AttemptBinding#CONFIGURATION_CHANGED}: NOT_SENT, never retried, not a
     * provider fault), so a decision made on one configuration never dispatches another. Unbound (no pinned
     * snapshot: probes, fixtures): the live rows, as before.
     */
    private Serialization serialization(String model, dev.pointsman.gateway.routing.AttemptBinding binding) {
        beforeSerialization.run();
        RegistrySnapshot live = registry.snapshot();
        if (binding != null && binding.pinned() != live) {
            RegistrySnapshot pinned = binding.pinned();
            RegistrySnapshot.ProviderEntry pinnedRow = pinned.providers().get(providerName);
            RegistrySnapshot.ProviderEntry liveRow = live == null ? null : live.providers().get(providerName);
            if (!dev.pointsman.gateway.registry.GenerationControls.sameGenerationIdentity(
                        pinned.entry(model), live == null ? null : live.entry(model))
                    || !java.util.Objects.equals(pinnedRow, liveRow)) {
                throw new ProviderUnavailableException(providerName, model,
                        new dev.pointsman.gateway.routing.SingleAttemptDispatch.NotDispatchedException(
                                dev.pointsman.gateway.routing.AttemptBinding.CONFIGURATION_CHANGED));
            }
        }
        RegistrySnapshot source = binding != null ? binding.pinned() : live;
        String effort = source == null ? null
                : dev.pointsman.gateway.registry.GenerationControls.reasoningEffort(source.entry(model));
        String thinkingMode = source == null ? null
                : dev.pointsman.gateway.registry.GenerationControls.thinkingMode(source.entry(model));
        return new Serialization(resolveEntry(live), effort, thinkingMode);
    }

    @Override
    public ChatCompletionResponse complete(ChatCompletionRequest req, dev.pointsman.gateway.routing.AttemptBinding binding) {
        log.debug("dynamic sync call provider={} model={}", providerName, req.model());
        Serialization bound = serialization(req.model(), binding);
        DynamicChatModelCache.Entry entry = bound.entry();
        QuirkSet quirks = entry.quirks();
        // Native usage trust (20 Oct 2026): the raw usage is validated against the row's declared dialect before the
        // SDK drops what could contradict it; an untrusted one is marked here and floored at settlement.
        NativeUsageCapture.Holder usageCapture = new NativeUsageCapture.Holder(
                NativeUsageCapture.chatDialect(quirks.reasoningTokens()));
        try {
            ChatResponse aiResponse = NativeUsageCapture.withSync(usageCapture, () -> entry.chatModel()
                    .call(OpenAiDtoMapper.buildPrompt(req, quirks, false, bound.effort(), bound.thinkingMode())));
            // Sync reasoning is wire-captured (Spring AI 1.1.0 only maps it for streams); attach
            // only when the quirk AND the opt-in agree — otherwise the capture is discarded.
            String reasoning = attachReasoning(quirks) ? ReasoningWireCapture.take() : null;
            return NativeUsageCapture.mark(OpenAiDtoMapper.mapResponse(aiResponse, req.model(), reasoning,
                    quirks.reasoningTokens()), usageCapture, providerName);
        } catch (GatewayException ge) {
            throw ge;
        } catch (Exception ex) {
            throw mapError(quirks, req.model(), ex);
        } finally {
            ReasoningWireCapture.clear();
        }
    }

    @Override
    public Flux<ChatChunk> stream(ChatCompletionRequest req, dev.pointsman.gateway.routing.AttemptBinding binding) {
        log.debug("dynamic stream call provider={} model={}", providerName, req.model());
        String chunkId = OpenAiDtoMapper.generateId();
        long created = Instant.now().getEpochSecond();
        Serialization bound;
        try {
            bound = serialization(req.model(), binding);
        } catch (GatewayException ge) {
            return Flux.error(ge);
        }
        DynamicChatModelCache.Entry entry = bound.entry();
        QuirkSet quirks = entry.quirks();
        // Resolved HERE, on the request thread, where MDC is populated — the mapping lambdas
        // below run on netty threads and must capture the decision, not re-read MDC.
        boolean attachReasoning = attachReasoning(quirks);
        NativeUsageCapture.Holder usageCapture = new NativeUsageCapture.Holder(
                NativeUsageCapture.chatDialect(quirks.reasoningTokens()));
        return NativeUsageCapture.withStream(usageCapture,
                        entry.chatModel().stream(OpenAiDtoMapper.buildPrompt(req, quirks, true,
                                bound.effort(), bound.thinkingMode())))
                .map(aiChunk -> NativeUsageCapture.mark(OpenAiDtoMapper.mapChunk(aiChunk, req.model(), chunkId, created,
                        attachReasoning, quirks.reasoningTokens()), usageCapture, providerName))
                .onErrorMap(ex -> !(ex instanceof GatewayException),
                        ex -> mapError(quirks, req.model(), ex))
                .doOnError(ex -> log.error("dynamic streaming error provider={} model={}: {}",
                        providerName, req.model(), dev.pointsman.gateway.exception.ProviderErrorSummary.of(ex)));   // inv. 5
    }

    /**
     * The current row's cache entry (ChatModel + quirks) — rebuilt by the cache on any row change.
     * A missing/disabled row or a failed build (unresolvable credential, unknown quirk) surfaces as
     * provider-unavailable: typed, loud, chain-advancing — never a silent null-key call upstream.
     */
    private DynamicChatModelCache.Entry resolveEntry(RegistrySnapshot snap) {
        RegistrySnapshot.ProviderEntry entry = snap == null ? null : snap.providers().get(providerName);
        // Every refusal below happens BEFORE a client exists, so nothing can have left the gateway: each carries a
        // NotDispatchedException, which records the attempt's dispatch NOT_SENT rather than an answered send.
        if (entry == null || !entry.enabled()) {
            throw new ProviderUnavailableException(providerName, null,
                    new dev.pointsman.gateway.routing.SingleAttemptDispatch.NotDispatchedException("adapter_unbuildable",
                            new IllegalStateException("provider row " + (entry == null ? "missing" : "disabled")
                                    + " in the registry snapshot")));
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
            if (selected != null && member == null) {
                // D2: a key was EXPLICITLY selected for this attempt and is no longer in the row (deleted or disabled
                // since selection). Another key - the pool's first - must not silently stand in for it: refuse, typed
                // as unsent, so the ladder advances and an auxiliary caller releases its reservation.
                throw new ProviderUnavailableException(providerName, null,
                        new dev.pointsman.gateway.routing.SingleAttemptDispatch.NotDispatchedException(
                                "selected_credential_gone"));
            }
            return member == null ? chatModels.ensureEntry(entry)
                                  : chatModels.ensureEntry(entry, member);
        } catch (IllegalStateException buildFailure) {
            // Unresolvable credential / unknown quirk / cache bound — provider-unhealthy,
            // feeds the commit-4 probe.
            throw new ProviderUnavailableException(providerName, null,
                    new dev.pointsman.gateway.routing.SingleAttemptDispatch.NotDispatchedException(
                            "adapter_unbuildable", buildFailure));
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
