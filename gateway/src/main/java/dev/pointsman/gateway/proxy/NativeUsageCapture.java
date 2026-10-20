package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.QuirkSet;
import io.micrometer.core.instrument.Metrics;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * NATIVE USAGE TRUST (20 October 2026): a provider's usage is validated on the RAW response, at the native boundary,
 * before Spring AI 1.1.8 drops the fields that can contradict it, and an internally inconsistent usage never becomes
 * an OBSERVED provider report.
 *
 * <p><b>Why here.</b> The SDK's typed usage records cannot carry what has to be checked: the chat-completions record has
 * no cache hit/miss split, the Messages record no 5-minute/1-hour cache-creation split; Jackson truncates a fractional
 * count and coerces a string; and an out-of-{@code int} count fails the WHOLE response, losing a valid answer with it.
 * So the bytes are read here, exactly once (no provider request is repeated), with bounds: a sync body up to
 * {@link #MAX_BODY} bytes, an SSE line up to {@link #MAX_LINE}; past either, the usage of that send is UNVERIFIED
 * ({@code native_usage_unaudited}) and the bytes pass through untouched. Non-2xx responses are never read.
 *
 * <p><b>What is checked</b> is only what the declared dialect documents (the dialect comes from the adapter, from the
 * row's quirk or the code adapter's protocol): count validity everywhere (a JSON integer in {@code [0, 2^31-1]}),
 * the required fields, and the relationships listed in {@link #validate}. Missing is never zero: no usage object at
 * all is the existing ABSENT path; an absent optional breakdown is valid; a present contradictory one is not; an
 * explicit 0/0/0 is valid.
 *
 * <p><b>What an invalid usage becomes.</b> The usage object (and only it - answer bytes are never changed) is rewritten
 * to the conservative reinterpretation of section 4 of the batch's usage trust policy, so the SDK still parses the
 * answer and every downstream reader sees integers it can price; the adapter then marks the mapped usage
 * {@link Usage#unverifiedBecause estimated + unverified}, the router or the stream settlement floors it at what
 * admission reserved ({@link #floorToAdmitted}), and the ledger records ESTIMATED. The learner reads the marker and
 * takes no cost from it.
 *
 * <p><b>Scope.</b> Both hooks are inert unless an adapter bound a {@link Holder}: a ThreadLocal for a sync send (the
 * blocking RestClient runs interceptors on the calling thread - the {@code DispatchHeader} pattern), the Reactor
 * context for a stream. So the same hooks can sit on the shared Boot builders without touching the policy client or
 * the guardrail transports.
 */
public final class NativeUsageCapture {

    /** The usage dialect the adapter declares: chat completions with reasoning inside or outside completion, or Messages. */
    public enum Dialect { CHAT_REASONING_INCLUDED, CHAT_REASONING_EXCLUDED, MESSAGES }

    /** The Reactor context key a provider stream carries its holder under. */
    public static final String CONTEXT_KEY = "pointsman.native-usage";
    static final int MAX_BODY = 16 * 1024 * 1024;
    static final int MAX_LINE = 1024 * 1024;
    static final int MAX_REASON = 160;
    private static final long MAX_COUNT = Integer.MAX_VALUE;

    /** Exact numbers both ways: a fractional or oversized count is seen as written, and a rewrite keeps every other
     *  number in the body exactly as the provider wrote it. */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true))
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);

    private static final ThreadLocal<Holder> CURRENT = new ThreadLocal<>();

    private NativeUsageCapture() {
    }

    /** The dialect of an OpenAI-compatible row: its {@code reasoningTokens} quirk. */
    public static Dialect chatDialect(QuirkSet.ReasoningTokens reasoningTokens) {
        return reasoningTokens == QuirkSet.ReasoningTokens.EXCLUDED_FROM_COMPLETION
                ? Dialect.CHAT_REASONING_EXCLUDED : Dialect.CHAT_REASONING_INCLUDED;
    }

    /** One send's capture: the first untrusted reason, if any (a stream may carry several usage objects). */
    public static final class Holder {
        final Dialect dialect;
        private volatile String reason;
        private volatile String code;

        public Holder(Dialect dialect) {
            this.dialect = dialect;
        }

        /** Null when every usage this send carried was trusted (or none was carried). */
        public String unverifiedReason() {
            return reason;
        }

        /** The closed reason code alone (a metric label), null when trusted. */
        public String reasonCode() {
            return code;
        }

        synchronized void untrusted(String code, String detail) {
            if (reason == null) {
                this.code = code;
                String r = detail == null || detail.isEmpty() ? code : code + ": " + detail;
                this.reason = r.length() > MAX_REASON ? r.substring(0, MAX_REASON) : r;
            }
        }
    }

    // ── binding ────────────────────────────────────────────────────────────────

    /** Runs one sync send with {@code holder} bound; the previous binding (if any) is restored. */
    public static <T> T withSync(Holder holder, Supplier<T> send) {
        Holder previous = CURRENT.get();
        CURRENT.set(holder);
        try {
            return send.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** The provider stream carrying {@code holder} to its WebClient exchange. */
    public static <T> Flux<T> withStream(Holder holder, Flux<T> providerStream) {
        return providerStream.contextWrite(ctx -> ctx.put(CONTEXT_KEY, holder));
    }

    // ── marking what the adapter mapped ────────────────────────────────────────

    /** The mapped sync response, its usage marked when the capture did not trust the native one. */
    public static ChatCompletionResponse mark(ChatCompletionResponse mapped, Holder holder, String provider) {
        if (holder == null || holder.unverifiedReason() == null || mapped == null || mapped.usage() == null) {
            return mapped;
        }
        countUntrusted(provider, holder);
        return mapped.withUsage(mapped.usage().unverifiedBecause(holder.unverifiedReason()));
    }

    /** The mapped stream chunk, its usage (the final chunk's) marked likewise. */
    public static ChatChunk mark(ChatChunk mapped, Holder holder, String provider) {
        if (holder == null || holder.unverifiedReason() == null || mapped == null || mapped.usage() == null) {
            return mapped;
        }
        countUntrusted(provider, holder);
        return new ChatChunk(mapped.id(), mapped.object(), mapped.created(), mapped.model(), mapped.choices(),
                mapped.usage().unverifiedBecause(holder.unverifiedReason()));
    }

    private static void countUntrusted(String provider, Holder holder) {
        Metrics.counter("gateway.usage.native_invalid", "provider", String.valueOf(provider),
                "reason", String.valueOf(holder.reasonCode())).increment();
    }

    /**
     * The booking of an UNTRUSTED usage: never below what admission reserved for the request (its prompt estimate and
     * its output reservation), so a provider's unusable numbers can neither refund the reservation nor read as a small
     * bill. A trusted usage is returned unchanged - a valid overrun above the reservation is never clamped.
     */
    public static Usage floorToAdmitted(Usage usage, Long admittedPrompt, Long admittedOutput) {
        if (usage == null || !usage.untrusted()) {
            return usage;
        }
        long prompt = Math.max(usage.promptTokens(), admittedPrompt == null ? 0L : admittedPrompt);
        long completion = Math.max(usage.completionTokens(), admittedOutput == null ? 0L : admittedOutput);
        int p = (int) Math.min(MAX_COUNT, prompt);
        int c = (int) Math.min(MAX_COUNT, completion);
        Integer uncached = usage.uncachedPromptTokens() == null ? null
                : usage.uncachedPromptTokens() + (p - usage.promptTokens());   // the extra prompt is booked as uncached input
        return new Usage(p, c, (int) Math.min(MAX_COUNT, (long) p + c), uncached, usage.cacheReadTokens(),
                usage.cacheWriteTokens(), Boolean.TRUE, usage.unverified());
    }

    // ── the sync hook ──────────────────────────────────────────────────────────

    /** For every RestClient a provider sends through: inert unless an adapter bound a holder on this thread. */
    public static ClientHttpRequestInterceptor restInterceptor() {
        return (request, body, execution) -> {
            Holder holder = CURRENT.get();
            ClientHttpResponse response = execution.execute(request, body);
            if (holder == null || !response.getStatusCode().is2xxSuccessful()) {
                return response;
            }
            InputStream in = response.getBody();
            byte[] head = in.readNBytes(MAX_BODY + 1);
            if (head.length > MAX_BODY) {
                holder.untrusted("native_usage_unaudited", "body_over_" + MAX_BODY);
                return new Replayed(response, new SequenceInputStream(new ByteArrayInputStream(head), in), -1);
            }
            byte[] out = inspectBody(head, holder);
            return new Replayed(response, new ByteArrayInputStream(out), out == head ? -1 : out.length);
        };
    }

    /** The body as it goes on to the SDK: unchanged unless its usage was invalid, then with only {@code usage} rewritten. */
    static byte[] inspectBody(byte[] body, Holder holder) {
        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (IOException notJson) {
            return body;   // not a JSON body - nothing to audit, forwarded unchanged (the SDK decides what it is)
        }
        if (!(root instanceof ObjectNode obj) || !(obj.get("usage") instanceof ObjectNode usage)) {
            return body;   // no usage object: the ABSENT path, unchanged
        }
        Verdict v = validate(holder.dialect, usage, null);
        if (v.valid()) {
            return body;
        }
        holder.untrusted(v.code(), v.detail());
        obj.set("usage", v.sanitized());
        try {
            return MAPPER.writeValueAsBytes(obj);
        } catch (IOException e) {
            return body;
        }
    }

    /** A response whose body was read once and is replayed (rewritten or not); the length header follows a rewrite. */
    private static final class Replayed implements ClientHttpResponse {
        private final ClientHttpResponse original;
        private final InputStream body;
        private final HttpHeaders headers;

        Replayed(ClientHttpResponse original, InputStream body, long rewrittenLength) {
            this.original = original;
            this.body = body;
            if (rewrittenLength >= 0) {
                HttpHeaders copy = new HttpHeaders();
                copy.putAll(original.getHeaders());
                copy.setContentLength(rewrittenLength);
                this.headers = HttpHeaders.readOnlyHttpHeaders(copy);
            } else {
                this.headers = original.getHeaders();
            }
        }

        @Override public HttpStatusCode getStatusCode() throws IOException { return original.getStatusCode(); }
        @Override public String getStatusText() throws IOException { return original.getStatusText(); }
        @Override public HttpHeaders getHeaders() { return headers; }
        @Override public InputStream getBody() { return body; }
        @Override public void close() { original.close(); }
    }

    // ── the streaming hook ─────────────────────────────────────────────────────

    /** For every WebClient a provider streams through: inert unless the stream carries a holder in its context. */
    public static ExchangeFilterFunction webFilter() {
        return (request, next) -> Mono.deferContextual(ctx -> {
            Holder holder = ctx.hasKey(CONTEXT_KEY) ? ctx.<Holder>get(CONTEXT_KEY) : null;
            if (holder == null) {
                return next.exchange(request);
            }
            return next.exchange(request).map(response -> response.statusCode().is2xxSuccessful()
                    ? response.mutate().body(body -> scanEvents(body, holder)).build()
                    : response);
        });
    }

    /** Re-chunks the SSE body into whole lines (the bytes of every line unchanged unless its usage was invalid). */
    static Flux<DataBuffer> scanEvents(Flux<DataBuffer> body, Holder holder) {
        return Flux.defer(() -> {
            LineScanner scanner = new LineScanner(holder);
            return body.map(scanner::accept)
                    .concatWith(Mono.fromSupplier(scanner::flush))
                    .filter(buffer -> {
                        if (buffer.readableByteCount() > 0) {
                            return true;
                        }
                        DataBufferUtils.release(buffer);
                        return false;
                    });
        });
    }

    /** One stream's line state. Not thread-safe: a body's buffers arrive serially. */
    static final class LineScanner {
        private final Holder holder;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private boolean passThrough;

        LineScanner(Holder holder) {
            this.holder = holder;
        }

        DataBuffer accept(DataBuffer in) {
            byte[] bytes = new byte[in.readableByteCount()];
            in.toByteBuffer(in.readPosition(), ByteBuffer.wrap(bytes), 0, bytes.length);
            DataBufferUtils.release(in);
            if (passThrough) {
                return wrap(bytes);
            }
            pending.writeBytes(bytes);
            byte[] all = pending.toByteArray();
            int lastNewline = -1;
            for (int i = all.length - 1; i >= 0; i--) {
                if (all[i] == '\n') {
                    lastNewline = i;
                    break;
                }
            }
            if (lastNewline < 0) {
                if (all.length > MAX_LINE) {
                    // A line this long is not an SSE event the gateway can audit: the rest of the stream passes
                    // through untouched and its usage is not trusted.
                    holder.untrusted("native_usage_unaudited", "line_over_" + MAX_LINE);
                    passThrough = true;
                    pending.reset();
                    return wrap(all);
                }
                return wrap(new byte[0]);
            }
            pending.reset();
            pending.write(all, lastNewline + 1, all.length - lastNewline - 1);
            return wrap(processLines(all, lastNewline + 1));
        }

        DataBuffer flush() {
            byte[] rest = pending.toByteArray();
            pending.reset();
            return wrap(passThrough || rest.length == 0 ? rest : processLines(rest, rest.length));
        }

        private byte[] processLines(byte[] all, int end) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(end + 64);
            int start = 0;
            while (start < end) {
                int nl = start;
                while (nl < end && all[nl] != '\n') nl++;
                int lineEnd = nl < end ? nl + 1 : end;   // include the newline when there is one
                out.writeBytes(processLine(all, start, lineEnd));
                start = lineEnd;
            }
            return out.toByteArray();
        }

        private byte[] processLine(byte[] all, int from, int to) {
            if (to - from > MAX_LINE) {
                // an event this long is not one the gateway audits: forwarded untouched, and its usage is not trusted
                holder.untrusted("native_usage_unaudited", "line_over_" + MAX_LINE);
                return copy(all, from, to);
            }
            String line = new String(all, from, to - from, StandardCharsets.UTF_8);
            String trimmed = line.stripTrailing();
            if (!trimmed.startsWith("data:")) {
                return copy(all, from, to);
            }
            String payload = trimmed.substring(5).strip();
            if (payload.isEmpty() || "[DONE]".equals(payload)) {
                return copy(all, from, to);
            }
            String rewritten = inspectEvent(payload, holder);
            if (rewritten == null) {
                return copy(all, from, to);
            }
            String eol = line.substring(trimmed.length());   // "\n" or "\r\n", kept as received
            return ("data: " + rewritten + eol).getBytes(StandardCharsets.UTF_8);
        }

        private static byte[] copy(byte[] all, int from, int to) {
            byte[] b = new byte[to - from];
            System.arraycopy(all, from, b, 0, b.length);
            return b;
        }

        private static DataBuffer wrap(byte[] bytes) {
            return DefaultDataBufferFactory.sharedInstance.wrap(bytes);
        }
    }

    /** One SSE event's JSON: null when it stays as received, else the event with only its invalid usage rewritten. */
    static String inspectEvent(String json, Holder holder) {
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (IOException notJson) {
            return null;
        }
        if (!(root instanceof ObjectNode event)) {
            return null;
        }
        ObjectNode owner;
        String eventType = null;
        if (holder.dialect == Dialect.MESSAGES) {
            String type = event.path("type").asText("");
            if ("message_start".equals(type) && event.get("message") instanceof ObjectNode message) {
                owner = message;
                eventType = type;
            } else if ("message_delta".equals(type)) {
                owner = event;
                eventType = type;
            } else {
                return null;
            }
        } else {
            owner = event;
        }
        if (!(owner.get("usage") instanceof ObjectNode usage)) {
            return null;
        }
        Verdict v = validate(holder.dialect, usage, eventType);
        if (v.valid()) {
            return null;
        }
        holder.untrusted(v.code(), v.detail());
        owner.set("usage", v.sanitized());
        try {
            return MAPPER.writeValueAsString(event);
        } catch (IOException e) {
            return null;
        }
    }

    // ── validation (pure) ──────────────────────────────────────────────────────

    /** The outcome for one usage object: valid, or the first reason with its conflicting integers and the rewrite. */
    record Verdict(boolean valid, String code, String detail, ObjectNode sanitized) {
        static final Verdict VALID = new Verdict(true, null, null, null);
    }

    /** One count field as written: absent, a valid integer, or invalid with its kind (never its text). */
    private record Count(String field, boolean present, Long value, String problem, long conservative) {
        boolean valid() {
            return present && problem == null;
        }
    }

    private static Count count(JsonNode parent, String field) {
        JsonNode n = parent == null ? null : parent.get(field);
        if (n == null || n.isNull() || n.isMissingNode()) {
            return new Count(field, false, null, null, 0);
        }
        if (n.isIntegralNumber()) {
            java.math.BigInteger v = n.bigIntegerValue();
            if (v.signum() < 0) {
                return new Count(field, true, null, "negative_count", 0);
            }
            if (v.compareTo(java.math.BigInteger.valueOf(MAX_COUNT)) > 0) {
                return new Count(field, true, null, "count_overflow", 0);
            }
            return new Count(field, true, v.longValue(), null, v.longValue());
        }
        if (n.isNumber()) {
            BigDecimal d;
            try {
                d = n.decimalValue();
            } catch (NumberFormatException nonFinite) {
                return new Count(field, true, null, "count_overflow", 0);   // an infinity read as a double
            }
            if (d.signum() < 0) {
                return new Count(field, true, null, "negative_count", 0);
            }
            if (d.compareTo(BigDecimal.valueOf(MAX_COUNT)) > 0) {
                return new Count(field, true, null, "count_overflow", 0);
            }
            if (d.stripTrailingZeros().scale() <= 0) {
                return new Count(field, true, d.longValueExact(), null, d.longValueExact());   // 40.0 is the integer 40
            }
            return new Count(field, true, null, "non_integral_count", d.setScale(0, RoundingMode.CEILING).longValue());
        }
        return new Count(field, true, null, "non_numeric_count", 0);
    }

    private static String describe(Count c) {
        if (c.valid()) {
            return c.field() + "=" + c.value();
        }
        return c.field() + "=" + c.problem();
    }

    /**
     * The documented relationships, per dialect ({@code eventType} is a Messages stream event, else null):
     * <ul>
     *   <li>chat completions, either dialect: {@code prompt_tokens} and {@code completion_tokens} required;
     *       {@code prompt_tokens_details.cached_tokens <= prompt_tokens}; when the cache hit/miss split is reported,
     *       hit and miss each {@code <= prompt_tokens} and, both present, {@code hit + miss == prompt_tokens};</li>
     *   <li>reasoning included: {@code completion_tokens_details.reasoning_tokens <= completion_tokens} and
     *       {@code total_tokens == prompt + completion} when a total is reported;</li>
     *   <li>reasoning excluded: {@code total_tokens == prompt + completion + reasoning} when both are reported, else
     *       {@code total_tokens >= prompt + completion};</li>
     *   <li>Messages: {@code input_tokens} and {@code output_tokens} required (a {@code message_delta} carries
     *       {@code output_tokens} only); when the {@code cache_creation} breakdown is present its 5-minute and 1-hour
     *       parts sum to {@code cache_creation_input_tokens}.</li>
     * </ul>
     * Every count present must be a JSON integer in {@code [0, 2^31-1]}.
     */
    static Verdict validate(Dialect dialect, JsonNode usage, String eventType) {
        return dialect == Dialect.MESSAGES ? validateMessages(usage, eventType) : validateChat(dialect, usage);
    }

    private static Verdict validateChat(Dialect dialect, JsonNode u) {
        Count prompt = count(u, "prompt_tokens");
        Count completion = count(u, "completion_tokens");
        Count total = count(u, "total_tokens");
        Count cached = count(u.get("prompt_tokens_details"), "cached_tokens");
        Count reasoning = count(u.get("completion_tokens_details"), "reasoning_tokens");
        Count hit = count(u, "prompt_cache_hit_tokens");
        Count miss = count(u, "prompt_cache_miss_tokens");
        List<Count> all = List.of(prompt, completion, total, cached, reasoning, hit, miss);

        String code = null;
        List<Count> conflict = new ArrayList<>();
        for (Count c : all) {
            if (c.present() && !c.valid()) {
                code = c.problem();
                conflict.add(c);
                break;
            }
        }
        if (code == null && (!prompt.present() || !completion.present())) {
            code = "partial_usage";
            conflict.add(prompt);
            conflict.add(completion);
        }
        if (code == null && cached.present() && cached.value() > prompt.value()) {
            code = "cached_exceeds_prompt";
            conflict.add(prompt);
            conflict.add(cached);
        }
        if (code == null && (hit.present() || miss.present())) {
            long h = hit.present() ? hit.value() : 0;
            long m = miss.present() ? miss.value() : 0;
            if (h > prompt.value() || m > prompt.value() || (hit.present() && miss.present() && h + m != prompt.value())) {
                code = "cache_split_mismatch";
                conflict.add(prompt);
                conflict.add(hit);
                conflict.add(miss);
            }
        }
        if (code == null && dialect == Dialect.CHAT_REASONING_INCLUDED) {
            if (reasoning.present() && reasoning.value() > completion.value()) {
                code = "reasoning_exceeds_completion";
                conflict.add(completion);
                conflict.add(reasoning);
            } else if (total.present() && total.value() != prompt.value() + completion.value()) {
                code = "total_mismatch";
                conflict.add(prompt);
                conflict.add(completion);
                conflict.add(total);
            }
        }
        if (code == null && dialect == Dialect.CHAT_REASONING_EXCLUDED && total.present()) {
            long expected = prompt.value() + completion.value() + (reasoning.present() ? reasoning.value() : 0);
            if (reasoning.present() ? total.value() != expected : total.value() < expected) {
                code = "total_mismatch";
                conflict.add(prompt);
                conflict.add(completion);
                conflict.add(reasoning);
                conflict.add(total);
            }
        }
        if (code == null) {
            return Verdict.VALID;
        }
        // Section 4 of the policy: the conservative reading of what the provider may have billed. A count that is
        // not a valid integer contributes only its conservative value (0, or a fraction rounded up); the admitted
        // floor applied at settlement then dominates.
        long p = Math.max(Math.max(prompt.conservative(), cached.conservative()), hit.conservative() + miss.conservative());
        long c = completion.conservative();
        if (dialect == Dialect.CHAT_REASONING_INCLUDED) {
            if (reasoning.conservative() > c) {
                c = c + reasoning.conservative();
            }
        } else {
            c = c + reasoning.conservative();
        }
        if (total.valid()) {
            c = Math.max(c, total.value() - p);
        }
        p = Math.min(p, MAX_COUNT);
        c = Math.min(c, MAX_COUNT);
        ObjectNode sanitized = JsonNodeFactory.instance.objectNode();
        sanitized.put("prompt_tokens", (int) p);
        sanitized.put("completion_tokens", (int) c);
        sanitized.put("total_tokens", (int) Math.min(MAX_COUNT, p + c));
        return new Verdict(false, code, detail(conflict), sanitized);
    }

    private static Verdict validateMessages(JsonNode u, String eventType) {
        Count input = count(u, "input_tokens");
        Count output = count(u, "output_tokens");
        Count creation = count(u, "cache_creation_input_tokens");
        Count read = count(u, "cache_read_input_tokens");
        JsonNode breakdown = u.get("cache_creation");
        boolean hasBreakdown = breakdown != null && breakdown.isObject();
        Count fiveMin = count(hasBreakdown ? breakdown : null, "ephemeral_5m_input_tokens");
        Count oneHour = count(hasBreakdown ? breakdown : null, "ephemeral_1h_input_tokens");
        List<Count> all = List.of(input, output, creation, read, fiveMin, oneHour);

        String code = null;
        List<Count> conflict = new ArrayList<>();
        for (Count c : all) {
            if (c.present() && !c.valid()) {
                code = c.problem();
                conflict.add(c);
                break;
            }
        }
        boolean delta = "message_delta".equals(eventType);
        if (code == null && (!output.present() || (!delta && !input.present()))) {
            code = "partial_usage";
            conflict.add(input);
            conflict.add(output);
        }
        if (code == null && hasBreakdown && (fiveMin.present() || oneHour.present())) {
            long parts = (fiveMin.present() ? fiveMin.value() : 0) + (oneHour.present() ? oneHour.value() : 0);
            long declared = creation.present() ? creation.value() : 0;
            if (parts != declared) {
                code = "cache_creation_split_mismatch";
                conflict.add(creation);
                conflict.add(fiveMin);
                conflict.add(oneHour);
            }
        }
        if (code == null) {
            return Verdict.VALID;
        }
        long write = Math.max(creation.conservative(), fiveMin.conservative() + oneHour.conservative());
        ObjectNode sanitized = JsonNodeFactory.instance.objectNode();
        if (input.present() || !delta) {
            sanitized.put("input_tokens", (int) Math.min(MAX_COUNT, input.conservative()));
        }
        sanitized.put("output_tokens", (int) Math.min(MAX_COUNT, output.conservative()));
        if (creation.present() || write > 0) {
            sanitized.put("cache_creation_input_tokens", (int) Math.min(MAX_COUNT, write));
        }
        if (read.present()) {
            sanitized.put("cache_read_input_tokens", (int) Math.min(MAX_COUNT, read.conservative()));
        }
        return new Verdict(false, code, detail(conflict), sanitized);
    }

    private static String detail(List<Count> conflict) {
        StringBuilder sb = new StringBuilder();
        for (Count c : conflict) {
            if (!c.present()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(c.field()).append("=absent");
                continue;
            }
            if (sb.length() > 0) sb.append(' ');
            sb.append(describe(c));
        }
        return sb.toString();
    }
}
