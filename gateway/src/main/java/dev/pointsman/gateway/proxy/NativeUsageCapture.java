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

    /**
     * The usage dialect the adapter declares: chat completions with reasoning inside or outside completion, Messages, or
     * Ollama's native chat (newline-delimited JSON streams; its counts are checked for validity only, no relationship is
     * documented between them).
     */
    public enum Dialect { CHAT_REASONING_INCLUDED, CHAT_REASONING_EXCLUDED, MESSAGES, OLLAMA }

    /** The Reactor context key a provider stream carries its holder under. */
    public static final String CONTEXT_KEY = "pointsman.native-usage";
    static final int MAX_BODY = 16 * 1024 * 1024;
    /** AO-R3: the bound on one stream EVENT (all its lines) and on the pending buffer, not on one line. */
    static final int MAX_EVENT = 1024 * 1024;
    /** The previous name of {@link #MAX_EVENT}; kept for the existing controls. */
    static final int MAX_LINE = MAX_EVENT;
    /** PF-AO-1: a reported model identifier is kept to this many characters of a closed alphabet. */
    static final int MAX_MODEL_ID = 96;
    static final int MAX_REASON = 160;
    private static final long MAX_COUNT = Integer.MAX_VALUE;

    /** Exact numbers both ways: a fractional or oversized count is seen as written, and a rewrite keeps every other
     *  number in the body exactly as the provider wrote it. */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true))
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);

    private static final ThreadLocal<Holder> CURRENT = new ThreadLocal<>();

    /**
     * PF-AO-1 (trust completion, 20 Oct 2026): what ONE physical attempt accepts as the serving identity - the exact
     * native response ids its deployment declares (its pinned registry row: {@code accepted_response_models}, or exactly
     * its {@code model_id} when none is declared) - and what the provider reported, sanitized. Bound by the router around
     * each send ({@link #expecting}) and read by the holder an adapter creates for that send, so the accepted set is the
     * one pinned when the attempt began: a registry change in flight cannot authorize a response retroactively.
     */
    public static final class Expectation {
        private final java.util.Set<String> accepted;
        private volatile String reported;
        private volatile String unverified;

        public Expectation(java.util.Set<String> accepted) {
            this.accepted = java.util.Set.copyOf(accepted);
        }

        public java.util.Set<String> accepted() {
            return accepted;
        }

        /** The first model id the provider reported for this attempt, sanitized; null when it named none. */
        public String reported() {
            return reported;
        }

        /**
         * The native check's verdict for this attempt - the reason its usage or identity was not trusted, null when it
         * was - kept here as well as on the mapped usage, because the SDK can drop a reinterpreted usage altogether (a
         * Messages stream whose counts became 0/0 maps to no usage): the booking of such an attempt must still be the
         * floored untrusted booking, never a small estimate read off nothing (AO-R2).
         */
        public String unverified() {
            return unverified;
        }
    }

    private static final ThreadLocal<Expectation> EXPECTED = new ThreadLocal<>();

    /** Runs one send with {@code expectation} visible to the holder its adapter creates; the previous one is restored. */
    public static <T> T expecting(Expectation expectation, Supplier<T> send) {
        Expectation previous = EXPECTED.get();
        if (expectation == null) {
            EXPECTED.remove();
        } else {
            EXPECTED.set(expectation);
        }
        try {
            return send.get();
        } finally {
            if (previous == null) {
                EXPECTED.remove();
            } else {
                EXPECTED.set(previous);
            }
        }
    }

    /** The reported identifier as it may appear in a reason, a header, a log line or the dispatch row: a closed
     *  alphabet, bounded; anything outside it is replaced, never passed through. */
    public static String sanitizeModelId(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder b = new StringBuilder(Math.min(raw.length(), MAX_MODEL_ID + 1));
        for (int i = 0; i < raw.length() && b.length() < MAX_MODEL_ID; i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == ':' || c == '/' || c == '@' || c == '+' || c == '-';
            b.append(ok ? c : '_');
        }
        if (raw.length() > MAX_MODEL_ID) {
            b.append('~');
        }
        return b.toString();
    }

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
        /** PF-AO-1: the attempt's expectation, read when the adapter creates this holder (null = no identity check:
         *  a caller outside the router, e.g. a unit fixture). */
        final Expectation expectation;
        private volatile String reason;
        private volatile String code;
        private volatile String firstModel;

        public Holder(Dialect dialect) {
            this.dialect = dialect;
            this.expectation = EXPECTED.get();
        }

        /** The model the provider named first (raw), for the identity checks; null before any was named. */
        String firstModel() {
            return firstModel;
        }

        /** PF-AO-1: one reported identity. The first establishes it and must be accepted; a later different one is a
         *  conflict. Inert without an expectation. */
        synchronized void reportedModel(String model) {
            // F-2: a blank name names nothing (an Azure-style first chunk carries "model": ""): it neither establishes the
            // identity nor conflicts with it
            if (expectation == null || model == null || model.isBlank()) {
                return;
            }
            // F-3: an identity reason is the code alone. The reason reaches the client's usage object, and the provider's
            // concrete model is disclosed on X-Provider-Model only, never in the body (TransparencyContractTest); the
            // reported id is kept on the expectation, for the dispatch row's reported_model
            if (firstModel == null) {
                firstModel = model;
                expectation.reported = sanitizeModelId(model);
                if (!expectation.accepted.contains(model)) {
                    untrusted("native_model_mismatch", null);
                }
            } else if (!firstModel.equals(model)) {
                untrusted("native_model_conflict", null);
            }
        }

        /** PF-AO-1: a usage arrived and no identity has been named by this send: the serving model is unverified. */
        synchronized void usageWithoutIdentity() {
            if (expectation != null && firstModel == null) {
                untrusted("native_model_absent", null);
            }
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
            // The first reason stands, except that an unverified SERVING IDENTITY outranks a usage reason: it is what
            // keeps the answer out of the response cache (PF-AO-1), so it must not hide behind an earlier usage code.
            boolean identityOverUsage = this.code != null && code.startsWith("native_model_")
                    && !this.code.startsWith("native_model_");
            if (reason == null || identityOverUsage) {
                this.code = code;
                String r = detail == null || detail.isEmpty() ? code : code + ": " + detail;
                this.reason = r.length() > MAX_REASON ? r.substring(0, MAX_REASON) : r;
                if (expectation != null) {
                    expectation.unverified = this.reason;
                }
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
     * Finalize an assembled attempt after the last native event (also on abort/error). A late identity/usage failure
     * can occur on a usage-free frame, so per-chunk marking alone cannot taint the usage retained by an accumulator.
     * This preserves the reported counts and their cache split; admission's separate booking floor is applied later.
     * When the SDK retained no usage, the supplied estimates carry the verdict without inventing an observed bill.
     */
    public static ChatCompletionResponse finalizeResponse(ChatCompletionResponse assembled, Expectation expectation,
                                                          long estimatedPrompt, long estimatedCompletion) {
        if (assembled == null || expectation == null || expectation.unverified() == null) {
            return assembled;
        }
        Usage usage = assembled.usage();
        if (usage == null) {
            int prompt = (int) Math.min(Integer.MAX_VALUE, Math.max(0, estimatedPrompt));
            int completion = (int) Math.min(Integer.MAX_VALUE, Math.max(0, estimatedCompletion));
            usage = new Usage(prompt, completion, (int) Math.min(Integer.MAX_VALUE, (long) prompt + completion));
        }
        return assembled.withUsage(usage.unverifiedBecause(expectation.unverified()));
    }

    /** {@link #floorToAdmitted(Usage, Long, Long, BigDecimal)} without a money floor (tokens only). */
    public static Usage floorToAdmitted(Usage usage, Long admittedPrompt, Long admittedOutput) {
        return floorToAdmitted(usage, admittedPrompt, admittedOutput, null);
    }

    /**
     * The booking of an UNTRUSTED usage (native usage trust, corrected by AO-R2, 20 Oct 2026): its COUNTS never below
     * what admission reserved for the request (its prompt estimate and its output reservation), and its MONEY never
     * below {@code admittedMoney}, the physical attempt's own admitted reservation, which rides the booked usage as
     * {@link Usage#bookingFloorUsd} and is applied by {@code UsageCosts.cost}. Tokens alone did not guarantee the money:
     * an untrusted cache-read split kept its discount and could settle below the reservation. The reinterpreted cache
     * split is kept as evidence and priced (a reported cache-write PREMIUM can take the booking above the floor; a
     * discount can never take it below). No token is invented to make the money match. A trusted usage is returned
     * unchanged - a valid discount below, or a valid overrun above, the reservation is the bill.
     */
    public static Usage floorToAdmitted(Usage usage, Long admittedPrompt, Long admittedOutput, BigDecimal admittedMoney) {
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
                usage.cacheWriteTokens(), Boolean.TRUE, usage.unverified(), admittedMoney);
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
        if (!(root instanceof ObjectNode obj)) {
            return body;
        }
        // PF-AO-1: the serving identity the body names (a sync response names it once, at the top level)
        JsonNode named = obj.get("model");
        if (named != null && named.isTextual() && !named.asText().isBlank()) {
            holder.reportedModel(named.asText());
        } else {
            holder.usageWithoutIdentity();
        }
        if (holder.dialect == Dialect.OLLAMA) {
            return inspectOllama(obj, holder, body);
        }
        if (!(obj.get("usage") instanceof ObjectNode usage)) {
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

    /**
     * AO-R3 (trust completion, 20 Oct 2026): re-chunks the body into whole EVENTS and audits each one as the SDK will
     * parse it. Spring Web 6.2's SSE reader ends a line at LF (a CR before it is dropped), ends an event at an empty line,
     * joins an event's {@code data:} lines with LF (one space after the colon removed) and delivers the unterminated last
     * event at the end of the body; that is what is assembled here before any JSON is read. An Ollama stream is
     * newline-delimited JSON: each line is one event. Bytes are unchanged unless an event's usage was invalid; then only
     * that event's data lines are replaced, by one data line carrying the rewritten JSON, every other line kept in order.
     */
    static Flux<DataBuffer> scanEvents(Flux<DataBuffer> body, Holder holder) {
        return Flux.defer(() -> {
            EventScanner scanner = new EventScanner(holder);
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

    /** One stream's event state. Not thread-safe: a body's buffers arrive serially. */
    static final class EventScanner {
        private final Holder holder;
        /** The bytes of the current, unfinished event (its complete lines and a partial last line). */
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private boolean passThrough;

        EventScanner(Holder holder) {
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
            ByteArrayOutputStream out = new ByteArrayOutputStream(all.length + 64);
            int eventStart = 0;
            int lineStart = 0;
            boolean lines = holder.dialect == Dialect.OLLAMA;
            for (int i = 0; i < all.length; i++) {
                if (all[i] != '\n') {
                    continue;
                }
                int lineEnd = i + 1;
                boolean empty = i == lineStart || (i == lineStart + 1 && all[lineStart] == '\r');
                if (lines || empty) {
                    out.writeBytes(processEvent(all, eventStart, lineEnd));
                    eventStart = lineEnd;
                }
                lineStart = lineEnd;
            }
            pending.reset();
            int rest = all.length - eventStart;
            if (rest > MAX_EVENT) {
                // An event this long is not one the gateway audits: the rest of the stream passes through untouched and
                // its usage is not trusted (the bound is the whole event and the pending buffer, not one line).
                holder.untrusted("native_usage_unaudited", "event_over_" + MAX_EVENT);
                passThrough = true;
                out.write(all, eventStart, rest);
                return wrap(out.toByteArray());
            }
            pending.write(all, eventStart, rest);
            return wrap(out.toByteArray());
        }

        DataBuffer flush() {
            byte[] rest = pending.toByteArray();
            pending.reset();
            if (passThrough || rest.length == 0) {
                return wrap(rest);
            }
            return wrap(processEvent(rest, 0, rest.length));   // the unterminated last event, as Spring delivers it
        }

        /** One event's bytes {@code [from, to)}: as received, or with only its invalid usage rewritten. */
        private byte[] processEvent(byte[] all, int from, int to) {
            if (to - from > MAX_EVENT) {
                // a whole event that arrived at once can exceed the bound too: forwarded untouched, never trusted
                holder.untrusted("native_usage_unaudited", "event_over_" + MAX_EVENT);
                return copy(all, from, to);
            }
            List<int[]> lines = new ArrayList<>();
            for (int a = from, i = from; i < to; i++) {
                if (all[i] == '\n' || i == to - 1) {
                    lines.add(new int[] {a, i + 1});
                    a = i + 1;
                }
            }
            StringBuilder data = null;
            int firstData = -1;
            if (holder.dialect == Dialect.OLLAMA) {
                String line = text(all, from, to).strip();
                if (line.isEmpty()) {
                    return copy(all, from, to);
                }
                data = new StringBuilder(line);
            } else {
                for (int k = 0; k < lines.size(); k++) {
                    String line = text(all, lines.get(k)[0], lines.get(k)[1]);
                    if (line.startsWith("data:")) {
                        int index = line.length() > 5 && line.charAt(5) == ' ' ? 6 : 5;
                        data = data == null ? new StringBuilder() : data.append('\n');
                        data.append(line, Math.min(index, line.length()), line.length());
                        if (firstData < 0) {
                            firstData = k;
                        }
                    }
                }
            }
            if (data == null) {
                return copy(all, from, to);   // a comment, an event with no data, a blank line
            }
            String payload = data.toString();
            if (payload.isBlank() || "[DONE]".equals(payload.strip())) {
                return copy(all, from, to);
            }
            String rewritten;
            try {
                rewritten = inspectEvent(payload, holder);
            } catch (IOException notJson) {
                // The SDK would parse this payload; the gateway cannot. Whatever usage it carries is never trusted.
                holder.untrusted("native_usage_unaudited", "unparseable_event");
                return copy(all, from, to);
            }
            if (rewritten == null) {
                return copy(all, from, to);
            }
            if (holder.dialect == Dialect.OLLAMA) {
                return (rewritten + "\n").getBytes(StandardCharsets.UTF_8);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(to - from + 64);
            for (int k = 0; k < lines.size(); k++) {
                int[] l = lines.get(k);
                String line = text(all, l[0], l[1]);
                if (!line.startsWith("data:")) {
                    out.write(all, l[0], l[1] - l[0]);
                } else if (k == firstData) {
                    out.writeBytes(("data: " + rewritten + eol(all, l[0], l[1])).getBytes(StandardCharsets.UTF_8));
                }
            }
            return out.toByteArray();
        }

        /** A line's text without its terminator (LF, or CR LF). */
        private static String text(byte[] all, int from, int to) {
            int end = to;
            if (end > from && all[end - 1] == '\n') end--;
            if (end > from && all[end - 1] == '\r') end--;
            return new String(all, from, end - from, StandardCharsets.UTF_8);
        }

        private static String eol(byte[] all, int from, int to) {
            if (to - from >= 2 && all[to - 2] == '\r' && all[to - 1] == '\n') return "\r\n";
            return to > from && all[to - 1] == '\n' ? "\n" : "";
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

    /**
     * One event's JSON (the joined data of an SSE event, or one Ollama line): null when it stays as received, else the
     * event with only its invalid usage rewritten. Throws when the payload is not JSON (the caller marks the usage
     * unaudited). Also reports the serving identity the event names (PF-AO-1).
     */
    static String inspectEvent(String json, Holder holder) throws IOException {
        JsonNode root = MAPPER.readTree(json);
        if (!(root instanceof ObjectNode event)) {
            return null;
        }
        if (holder.dialect == Dialect.OLLAMA) {
            JsonNode named = event.get("model");
            if (named != null && named.isTextual()) {
                holder.reportedModel(named.asText());
            }
            boolean done = event.path("done").asBoolean(false);
            if (done && holder.firstModel() == null) {
                holder.usageWithoutIdentity();
            }
            byte[] original = json.getBytes(StandardCharsets.UTF_8);
            byte[] out = inspectOllama(event, holder, original);
            return out == original ? null : new String(out, StandardCharsets.UTF_8);
        }
        ObjectNode owner;
        String eventType = null;
        if (holder.dialect == Dialect.MESSAGES) {
            String type = event.path("type").asText("");
            if ("message_start".equals(type) && event.get("message") instanceof ObjectNode message) {
                JsonNode named = message.get("model");
                if (named != null && named.isTextual()) {
                    holder.reportedModel(named.asText());
                }
                owner = message;
                eventType = type;
            } else if ("message_delta".equals(type)) {
                owner = event;
                eventType = type;
            } else {
                return null;
            }
        } else {
            JsonNode named = event.get("model");
            if (named != null && named.isTextual()) {
                holder.reportedModel(named.asText());
            }
            owner = event;
        }
        if (!(owner.get("usage") instanceof ObjectNode usage)) {
            return null;
        }
        holder.usageWithoutIdentity();
        Verdict v = validate(holder.dialect, usage, eventType);
        if (v.valid()) {
            return null;
        }
        holder.untrusted(v.code(), v.detail());
        owner.set("usage", v.sanitized());
        return MAPPER.writeValueAsString(event);
    }

    /** Ollama's native chat: counts must be valid integers where present; nothing else is documented. */
    static byte[] inspectOllama(ObjectNode obj, Holder holder, byte[] original) {
        for (String field : List.of("prompt_eval_count", "eval_count")) {
            Count c = count(obj, field);
            if (c.present() && !c.valid()) {
                holder.untrusted(c.problem(), describe(c));
                obj.put(field, (int) Math.min(MAX_COUNT, c.conservative()));
                try {
                    return MAPPER.writeValueAsBytes(obj);
                } catch (IOException e) {
                    return original;
                }
            }
        }
        return original;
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
