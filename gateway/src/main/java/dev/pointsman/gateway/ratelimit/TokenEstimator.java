package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.routing.RequestProfile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The pre-call TPM/budget token estimate — deliberately <b>not a constant</b>. It is the counted prompt
 * tokens (a fast text estimate or an explicitly selected tokenizer) plus the caller's declared
 * {@code max_tokens} output cap, falling back to a configured default only when {@code max_tokens} is
 * absent. So a big prompt or a big requested output reserves proportionally and the pre-call TPM check has
 * real teeth; the post-call reconcile then corrects the reservation to the true usage.
 */
@Component
public class TokenEstimator {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TokenEstimator.class);
    private final int defaultOutputTokens;
    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> registry;
    private com.knuddels.jtokkit.api.EncodingRegistry encodings;
    private java.util.concurrent.Semaphore tokenizerSlots;
    private TokenizerAdmission tokenizerAdmission;
    /** Routing groups, for a request addressed to one (v1 qualification Q04.17); absent in unit-built estimators. */
    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.routing.CandidateResolver> candidates;
    private static final int ESTIMATED_CHAT_FRAMING_TOKENS = 3;

    public TokenEstimator(int defaultOutputTokens, String mode,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> registry) {
        this(defaultOutputTokens, mode, registry, 2);
    }

    public TokenEstimator(int defaultOutputTokens, String mode,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> registry,
            int maxConcurrent) {
        this(defaultOutputTokens, mode, registry, maxConcurrent, 16, 25);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TokenEstimator(@Value("${pointsman.ratelimit.tpm.default-output-estimate:4096}") int defaultOutputTokens,
                          @Value("${pointsman.tokens.mode:estimate}") String mode,
                          org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> registry,
                          @Value("${pointsman.tokens.max-concurrent-tokenizations:2}") int maxConcurrent,
                          @Value("${pointsman.tokens.max-waiting-tokenizations:16}") int maxWaiting,
                          @Value("${pointsman.tokens.admission-wait-ms:25}") long waitMillis) {
        this(defaultOutputTokens);
        if (maxConcurrent < 1) throw new IllegalArgumentException("pointsman.tokens.max-concurrent-tokenizations must be positive");
        this.tokenizerSlots = new java.util.concurrent.Semaphore(maxConcurrent, true);
        this.tokenizerAdmission = new TokenizerAdmission(tokenizerSlots, maxWaiting, waitMillis);
        log.info("Tokenizer admission limits: active={}, waiting={}, wait-ms={}", maxConcurrent, maxWaiting, waitMillis);
        this.registry = registry;
        if (!"estimate".equals(mode) && !"tokenizer".equals(mode))
            throw new IllegalArgumentException("pointsman.tokens.mode must be estimate or tokenizer");
        if ("tokenizer".equals(mode)) {
            encodings = com.knuddels.jtokkit.Encodings.newLazyEncodingRegistry();
            // Warm both supported tables before the gateway can become ready. Never use the
            // library's model-name inference: the operator owns the encoding on the model row.
            encodings.getEncoding(com.knuddels.jtokkit.api.EncodingType.CL100K_BASE).countTokensOrdinary("warm");
            encodings.getEncoding(com.knuddels.jtokkit.api.EncodingType.O200K_BASE).countTokensOrdinary("warm");
        }
    }

    /**
     * The default output size, reserved when {@code max_tokens} is absent and sent to every
     * provider, bounded further by the selected model's output limit and remaining window.
     * The shipped default moved from 512 to 4096 when that agreement was made: 512 was
     * the number Anthropic answers were allowed to exceed eightfold, and the recorded rationale
     * for this knob ("over-estimating is the safe direction for an admission gate") points the
     * other way. A request that omits max_tokens now reserves 4096 up front and is reconciled to
     * its true usage at the exit, exactly as before; a caller who wants a smaller reservation
     * sends max_tokens.
     */
    public TokenEstimator(@Value("${pointsman.ratelimit.tpm.default-output-estimate:4096}") int defaultOutputTokens) {
        if (defaultOutputTokens < 1) throw new IllegalArgumentException("default output estimate must be positive");
        this.defaultOutputTokens = defaultOutputTokens;
    }

    /** The assumed output size when max_tokens is absent, for projections that must not restate
     *  the default. This is the number TPM admission actually reserves with. */
    public int defaultOutputTokens() {
        return defaultOutputTokens;
    }

    public java.util.Map<String,Object> admissionReadiness() {
        if(tokenizerAdmission == null) return java.util.Map.of("mode", tokenizerMode()?"tokenizer":"estimate", "capacity", "unknown");
        return java.util.Map.of("mode", tokenizerMode()?"tokenizer":"estimate", "activeCapacity",tokenizerAdmission.activeCapacity(),"waitingCapacity",tokenizerAdmission.waitingCapacity(),"waitMs",tokenizerAdmission.waitMillis(),"active",tokenizerAdmission.active(),"waiting",tokenizerAdmission.waiting());
    }

    public long estimate(ChatCompletionRequest request) {
        return promptEstimate(request) + outputEstimate(request);
    }

    /**
     * THE one accounting result for a request (September 2026 review). Everything that must agree
     * about a request's size reads this, rather than each recomputing a number from whichever
     * inputs it happened to know about: before this existed the context filter counted message
     * text and the reservation counted text plus tool definitions, and on a tool-heavy request
     * they differed threefold.
     *
     * <p>The kind remains ESTIMATE in both modes. Fast mode does not cover provider message
     * framing or images beyond their accompanying text. Tokenizer mode counts ordinary text
     * with the declared encoding, estimates chat framing, and refuses images. Neither mode
     * claims provider-exact accounting.
     */
    public TokenAccount account(ChatCompletionRequest request) {
        return new TokenAccount(promptEstimate(request), outputEstimate(request),
                request.maxTokens() != null,
                TokenAccount.Kind.ESTIMATE,
                java.util.Set.of(TokenAccount.Component.TEXT, TokenAccount.Component.TOOLS),
                encodings == null ? "latin-chars/" + RequestProfile.charsPerToken() + "+utf8-foreign" : "declared-tokenizer+estimated-framing");
    }

    /** The counted-prompt half of {@link #estimate} — needed separately for per-model input pricing. */
    public long promptEstimate(ChatCompletionRequest request) {
        if (encodings != null) return tokenizedPrompt(request);
        long history = 0;
        for (var message : request.messages()) {
            if (message.toolCalls() != null) for (var call : message.toolCalls()) {
                if (call.function() != null) {
                    history += fastCount(call.function().name());
                    history += fastCount(call.function().arguments());
                }
            }
            history += fastCount(message.toolCallId()) + fastCount(message.name());
        }
        long text = request.messages().stream().mapToLong(m -> fastCount(m.content())).sum();
        return Math.max(1, text) + history + toolDefinitionTokens(request);
    }

    private static long fastCount(String text) {
        if (text == null || text.isEmpty()) return 0;
        long ascii = 0, nonAscii = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 128) ascii++;
            else nonAscii += cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
        }
        // Preserve the cheap Latin estimate; foreign scripts no longer get one token per
        // four UTF-16 code units. This remains an estimate, not a universal tokenizer bound.
        return Math.max(1L, ascii / RequestProfile.charsPerToken() + nonAscii);
    }

    /** Setter injection: the resolver sits in routing, which already depends on this estimator. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCandidateResolver(
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.routing.CandidateResolver> candidates) {
        this.candidates = candidates;
    }

    /**
     * The encodings to count a request with: its model row's declared one, or - for a request addressed to a routing
     * group - the ones its candidates' rows declare (v1 qualification gate 4, Q04.17: tokenizer mode refused every
     * group-addressed request with a 400, so the v1 profile's opt-in bandit/LinTS groups could not be called). Empty when
     * any row involved declares no supported encoding: that request cannot be counted and is refused, as before.
     *
     * <p>On the admission path the name is the RESOLVED route key (a model id or a group), never the raw requested name:
     * {@code RequestAdmission} resolves the authorised route first and counts it through {@link Counting}. The raw-name
     * path below ({@link #promptEstimate}) remains for callers outside admission.
     */
    private java.util.Set<String> encodingsFor(String model, dev.pointsman.gateway.registry.RegistrySnapshot snapshot) {
        // An omitted model names no row and no group: the defined refusal, not RegistrySnapshot.entry(null), whose
        // immutable map throws on a null key (Step 4 contract fixture, 9 Oct 2026: a 502 for a client's omission). The
        // admission path never reaches here with a null (it counts the resolved route); this stays as the safety net.
        if (model == null) return java.util.Set.of();
        String own = declaredEncoding(snapshot.entry(model));
        if (own != null) return java.util.Set.of(own);
        var resolver = candidates == null ? null : candidates.getIfAvailable();
        var group = resolver == null ? java.util.Optional.<dev.pointsman.gateway.routing.CandidateResolver.ResolvedGroup>empty()
                : resolver.resolve(model);
        if (group.isEmpty() || group.get().candidates().isEmpty()) return java.util.Set.of();
        var declared = new java.util.TreeSet<String>();
        for (var candidate : group.get().candidates()) {
            String encoding = declaredEncoding(snapshot.entry(candidate.model()));
            if (encoding == null) return java.util.Set.of();
            declared.add(encoding);
        }
        return declared;
    }

    /** A row's declared, supported token encoding ({@code capabilities.token_encoding}), or null. */
    public static String declaredEncoding(dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry row) {
        Object declared = row == null ? null : row.capabilities().get("token_encoding");
        return declared instanceof String name && (name.equals("cl100k_base") || name.equals("o200k_base")) ? name : null;
    }

    /** Whether this gateway counts prompts with a declared tokenizer ({@code pointsman.tokens.mode=tokenizer}). */
    public boolean tokenizerMode() {
        return encodings != null;
    }

    private static dev.pointsman.gateway.exception.UnsupportedRequestControlException uncountable() {
        return new dev.pointsman.gateway.exception.UnsupportedRequestControlException("model",
                "tokenizer mode requires a model row, or every candidate row of a routing group, with"
                        + " token_encoding=cl100k_base or o200k_base");
    }

    /** One request's exact-tokenizer counts, for admission's resolve-then-count flow. Tokenizer mode only. */
    public Counting counting(ChatCompletionRequest request) {
        if (encodings == null) throw new IllegalStateException("counting() is exact-tokenizer mode only");
        return new Counting(request);
    }

    /**
     * The counts of ONE request, memoised per encoding: admission may resolve more than once while the count settles,
     * and must never tokenize the same text with the same table twice. Every tokenization passes
     * {@link TokenizerAdmission} and releases its slot on every path.
     */
    public final class Counting {
        private final ChatCompletionRequest request;
        private final java.util.Map<String, Long> byEncoding = new java.util.HashMap<>();

        private Counting(ChatCompletionRequest request) {
            this.request = request;
        }

        /** The encodings {@code routeKey} (a model id or a group, on the pinned snapshot) is counted with; the defined
         *  400 when any row involved declares none. */
        public java.util.Set<String> encodingsOf(String routeKey,
                                                 dev.pointsman.gateway.registry.RegistrySnapshot snapshot) {
            java.util.Set<String> names = encodingsFor(routeKey, snapshot);
            if (names.isEmpty()) throw uncountable();
            return names;
        }

        /** The largest count over {@code names}: what admission reserves, so it never reserves less than any
         *  candidate counted with its own table would. */
        public long count(java.util.Set<String> names) {
            if (names.isEmpty()) throw uncountable();
            var missing = names.stream().filter(n -> !byEncoding.containsKey(n)).toList();
            if (!missing.isEmpty()) {
                tokenizerAdmission.acquire();
                try {
                    for (String name : missing) {
                        byEncoding.put(name, countWith(encodings.getEncoding(name).orElseThrow(), request));
                    }
                } finally { tokenizerSlots.release(); }
            }
            long largest = 0;
            for (String name : names) largest = Math.max(largest, byEncoding.get(name));
            return largest;
        }
    }

    private long tokenizedPrompt(ChatCompletionRequest request) {
        java.util.Set<String> names = encodingsFor(request.model(), registry.getObject().snapshot());
        if (names.isEmpty()) throw uncountable();
        tokenizerAdmission.acquire();
        try {
            // A group whose candidates declare different encodings is counted with each; the largest count is the one
            // admission reserves, so it never reserves less than the candidate that serves would have counted.
            long largest = 0;
            for (String name : names) largest = Math.max(largest, countWith(encodings.getEncoding(name).orElseThrow(), request));
            return largest;
        } finally { tokenizerSlots.release(); }
    }

    private long countWith(com.knuddels.jtokkit.api.Encoding encoding, ChatCompletionRequest request) {
        long count = ESTIMATED_CHAT_FRAMING_TOKENS; // estimated assistant priming; provider chat framing is not public/stable
        for (var m : request.messages()) {
            if (m.hasImage()) throw new dev.pointsman.gateway.exception.UnsupportedRequestControlException(
                    "messages", "tokenizer mode does not count image tokens; use estimate mode for vision");
            count += ESTIMATED_CHAT_FRAMING_TOKENS + count(encoding, m.role()) + count(encoding, m.content());
            count += count(encoding, m.name()) + count(encoding, m.toolCallId());
            if (m.toolCalls() != null) for (var call : m.toolCalls()) {
                if (call.function() != null) count += count(encoding, call.function().name())
                        + count(encoding, call.function().arguments());
            }
        }
        if (request.tools() != null) count += count(encoding,
                dev.pointsman.gateway.cache.CacheIdentity.encode(request.tools(), request.toolChoice()));
        return count;
    }

    /** Tokenizer admission state for operators (v1 qualification gate 3, Q03.02): the configured bounds are visible
     *  as they are used, not only as a startup line. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void registerAdmissionMetrics(io.micrometer.core.instrument.MeterRegistry metrics) {
        TokenizerAdmission admission = tokenizerAdmission;
        if (admission == null) return;
        io.micrometer.core.instrument.Gauge.builder("pointsman.tokens.admission.active", admission, TokenizerAdmission::active)
                .description("Exact tokenizations running (bounded by pointsman.tokens.max-concurrent-tokenizations)").register(metrics);
        io.micrometer.core.instrument.Gauge.builder("pointsman.tokens.admission.waiting", admission, TokenizerAdmission::waiting)
                .description("Requests waiting for a tokenizer slot (bounded by pointsman.tokens.max-waiting-tokenizations)").register(metrics);
        io.micrometer.core.instrument.FunctionCounter.builder("pointsman.tokens.admission.refused", admission, TokenizerAdmission::refused)
                .description("Requests refused tokenizer_busy: no slot within pointsman.tokens.admission-wait-ms").register(metrics);
    }

    private static int count(com.knuddels.jtokkit.api.Encoding encoding, String text) {
        return text == null ? 0 : encoding.countTokensOrdinary(text);
    }

    /**
     * T-3: TOOL DEFINITIONS ARE PROMPT TOKENS, and they were counted as zero.
     *
     * <p>{@code RequestProfile} counts message content, and a tool definition is not message
     * content — but the provider bills it as input all the same, and a realistic five-function
     * array is 500 to 2,000 tokens riding along on EVERY turn of an agent loop. Counted as zero,
     * TPM admission and the budget pre-check both under-reserved by that much on exactly the
     * traffic shape most likely to run hot.
     *
     * <p>The same proxy failure as the streamed-tool-call billing bug: an input derived from a
     * field that stopped covering what it used to. This is its request-side sibling.
     *
     * <p>It does not need to be ACCURATE. It needs to not be zero — the post-call reconcile
     * corrects the reservation against the provider's real usage at the exit, as it already does
     * for everything else. Same 4-chars/token heuristic the rest of the estimate uses, so it is
     * wrong in the same direction and by the same order as its neighbour rather than in a new way.
     *
     * <p>Deliberately NOT added to {@link RequestProfile}: that record's token count also feeds
     * routing-mode inference, so counting tools there would quietly push every tool-bearing
     * request toward QUALITY routing. Changing what the router picks is not what this ruling asked
     * for.
     */
    private static long toolDefinitionTokens(ChatCompletionRequest request) {
        if (request.tools() == null || request.tools().isEmpty()) {
            return 0L;
        }
        long tokens = 0L;
        for (var tool : request.tools()) {
            tokens += fastCount(tool.type());
            var fn = tool.function();
            if (fn != null) {
                tokens += fastCount(fn.name()) + fastCount(fn.description());
                tokens += fn.parameters() == null ? 0 : fastCount(fn.parameters().toString());
            }
        }
        if (request.toolChoice() != null) tokens += fastCount(request.toolChoice().toString());
        return Math.max(1L, tokens);
    }

    /** Estimate missing provider usage once, before any budget, health or ledger consumer. */
    public dev.pointsman.gateway.api.dto.Usage estimateUsage(ChatCompletionRequest request,
            dev.pointsman.gateway.api.dto.ChatCompletionResponse response) {
        return estimateUsage(promptEstimate(request), response);
    }

    /** The caller passes its already-computed admission estimate; no second BPE pass is needed. */
    public static dev.pointsman.gateway.api.dto.Usage estimateUsage(long promptEstimate,
            dev.pointsman.gateway.api.dto.ChatCompletionResponse response) {
        long output = 0;
        if (response.choices() != null) {
            for (var choice : response.choices()) {
                var message = choice.message();
                if (message == null) continue;
                output += fastCount(message.content()) + fastCount(message.reasoningContent());
                if (message.toolCalls() != null) {
                    for (var call : message.toolCalls()) {
                        if (call.function() != null) {
                            output += fastCount(call.function().name()) + fastCount(call.function().arguments());
                        }
                    }
                }
            }
        }
        int prompt = (int) Math.min(Integer.MAX_VALUE, Math.max(0, promptEstimate));
        int completion = (int) Math.min(Integer.MAX_VALUE - prompt, output);
        return new dev.pointsman.gateway.api.dto.Usage(prompt, completion, prompt + completion,
                null, null, null, true);
    }

    /** The output half of {@link #estimate}: the caller's {@code max_tokens} cap, or the configured default. */
    public long outputEstimate(ChatCompletionRequest request) {
        return request.maxTokens() != null ? request.maxTokens() : defaultOutputTokens;
    }
}
