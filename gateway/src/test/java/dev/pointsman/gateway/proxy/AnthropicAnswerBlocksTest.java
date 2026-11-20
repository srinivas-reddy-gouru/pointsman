package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.config.ProviderTemperatureDefaultsConfig;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.exception.strategy.AnthropicExceptionStrategy;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.streaming.StreamAccumulator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.anthropic.autoconfigure.AnthropicChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import reactor.core.publisher.Flux;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PB1: THE CLAUDE ANSWER IS EVERY TEXT BLOCK, AND NOTHING ELSE, through the real SDK on native bytes.
 *
 * <p>The actual-gateway wire check (19 October 2026, PB-1) found the adapter reading the FIRST Spring AI
 * generation: thinking-first answers returned the reasoning, redacted-first answers returned nothing, a
 * second text block was dropped, and thinking deltas were streamed as {@code content}. These pins drive a
 * REAL {@code AnthropicChatModel}, built by Spring AI's own auto-configuration exactly as the gateway builds
 * it, against an in-test native Messages endpoint that writes exact Anthropic bytes (JSON and SSE) - so the
 * proof is the SDK's own decoding, not hand-made {@code Generation} metadata. One fabricated-metadata pin at
 * the end covers the fallback for responses that do not carry the SDK's typed native record.
 *
 * <p>Both Claude model profiles of the benchmark record run every shape; the endpoint echoes the requested
 * model, so the sync {@code X-Provider-Model} disclosure is checked per profile. That verifies the adapter's
 * profiles on native fixtures, not live model availability.
 *
 * <p><b>Recorded SDK limitation (a refusal, not a leak).</b> Spring AI 1.1.8's stream decoder registers only
 * {@code text}, {@code thinking} and {@code tool_use} as {@code content_block_start} bodies, so a STREAMED
 * {@code redacted_thinking} block fails decoding and the stream errors. The adapter cannot repair that without
 * replacing the SDK's stream parser (out of PB1's scope); the pin holds that it stays an error with no
 * finished-looking ending and no leaked reasoning data.
 */
class AnthropicAnswerBlocksTest {

    private static final String REASONING = "Fixture reasoning: 3 + 4.";
    private static final String SIGNATURE = "c2lnbmF0dXJlLWZpeHR1cmU=";
    private static final String REDACTED = "ZW5jcnlwdGVkLXJlYXNvbmluZy1maXh0dXJl";
    private static final String PART1 = "Working through it.\n";
    private static final String PART2 = "Answer: 7";
    /** Legitimate answer text that talks ABOUT reasoning: block types decide, never words. */
    private static final String WORDY = "My thinking: the signature step is 3 + 4 (redacted data aside). Answer: 7";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static NativeMessages upstream;

    @BeforeAll
    static void startUpstream() throws IOException {
        upstream = new NativeMessages();
    }

    @AfterAll
    static void stopUpstream() {
        upstream.close();
    }

    // ── sync: native Messages JSON → AnthropicChatModel.call → mapResponse ─────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("sync control: an ordinary text answer, its finish, usage and provider model are unchanged")
    void syncTextOnly(String model) {
        upstream.sync("text_only", message("end_turn", USAGE, text(PART2)));
        sdk(provider -> {
            ChatCompletionResponse r = provider.complete(request("text_only", model));
            assertThat(answer(r)).isEqualTo(PART2);
            assertThat(r.choices().get(0).finishReason()).isEqualTo("stop");
            assertThat(r.usage().promptTokens()).isEqualTo(21);
            assertThat(r.usage().completionTokens()).isEqualTo(9);
            assertThat(r.providerModel()).as("the provider's own model claim survives").isEqualTo(model);
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("sync: thinking first - the answer is the text block, never the reasoning or its signature")
    void syncThinkingThenText(String model) {
        upstream.sync("thinking_text", message("end_turn", USAGE, thinking(REASONING, SIGNATURE), text(PART2)));
        sdk(provider -> {
            ChatCompletionResponse r = provider.complete(request("thinking_text", model));
            assertThat(answer(r)).as("baseline returned the thinking text here").isEqualTo(PART2);
            assertThat(answer(r)).doesNotContain(REASONING).doesNotContain(SIGNATURE);
            assertThat(r.choices().get(0).finishReason()).isEqualTo("stop");
            assertThat(r.usage().completionTokens()).isEqualTo(9);
            assertThat(r.providerModel()).isEqualTo(model);
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("sync: redacted thinking first - the answer is the text block, not empty, and no data leaks")
    void syncRedactedThenText(String model) {
        upstream.sync("redacted_text", message("end_turn", USAGE, redacted(REDACTED), text(PART2)));
        sdk(provider -> {
            ChatCompletionResponse r = provider.complete(request("redacted_text", model));
            assertThat(answer(r)).as("baseline returned an empty answer here").isEqualTo(PART2);
            assertThat(answer(r)).doesNotContain(REDACTED);
            assertThat(r.choices().get(0).finishReason()).isEqualTo("stop");
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("sync: several text blocks - all of them, in order, with no separator invented")
    void syncMultipleTextBlocks(String model) {
        upstream.sync("multi_text", message("end_turn", USAGE, text(PART1), text(PART2)));
        sdk(provider -> assertThat(answer(provider.complete(request("multi_text", model))))
                .as("baseline dropped the second block")
                .isEqualTo(PART1 + PART2));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("sync: reasoning interleaved between answer blocks - only the answer blocks, in order")
    void syncInterleavedBlocks(String model) {
        upstream.sync("interleaved", message("end_turn", USAGE,
                thinking(REASONING, SIGNATURE), text(PART1), redacted(REDACTED), text(PART2)));
        sdk(provider -> {
            String a = answer(provider.complete(request("interleaved", model)));
            assertThat(a).isEqualTo(PART1 + PART2);
            assertThat(a).doesNotContain(REASONING).doesNotContain(SIGNATURE).doesNotContain(REDACTED);
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("sync control: answer text that talks about thinking and signatures is kept verbatim")
    void syncAnswerAboutReasoningIsKept(String model) {
        upstream.sync("wordy", message("end_turn", USAGE, text(WORDY)));
        sdk(provider -> assertThat(answer(provider.complete(request("wordy", model)))).isEqualTo(WORDY));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("sync: thinking spent the whole budget - empty answer, finish length, usage and the truncation count kept")
    void syncThinkingOnlyTruncated(String model) {
        upstream.sync("thinking_only", message("max_tokens", USAGE, thinking(REASONING, SIGNATURE)));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        sdk(meters, provider -> {
            ChatCompletionResponse r = provider.complete(request("thinking_only", model));
            assertThat(answer(r)).as("the reasoning is not the answer, even when there is no answer").isEmpty();
            assertThat(r.choices().get(0).finishReason())
                    .as("the stop reason does not live on an answer block here; it must not be lost")
                    .isEqualTo("length");
            assertThat(r.usage()).as("a content-free answer still billed what it billed").isNotNull();
            assertThat(r.usage().completionTokens()).isEqualTo(9);
        });
        assertThat(meters.counter("gateway.provider.truncations", "provider", "anthropic", "reason", "max_tokens").count())
                .isEqualTo(1.0);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("sync control: no content blocks at all - empty answer, finish kept")
    void syncNoBlocks(String model) {
        upstream.sync("empty", message("end_turn", USAGE));
        sdk(provider -> {
            ChatCompletionResponse r = provider.complete(request("empty", model));
            assertThat(answer(r)).isEmpty();
            assertThat(r.choices().get(0).finishReason()).isEqualTo("stop");
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("sync: thinking first with prompt-cache usage - the cache normalization is untouched")
    void syncThinkingKeepsCacheAccounting(String model) {
        upstream.sync("cache", message("end_turn", CACHE_USAGE, thinking(REASONING, SIGNATURE), text(PART2)));
        sdk(provider -> {
            ChatCompletionResponse r = provider.complete(request("cache", model));
            assertThat(answer(r)).isEqualTo(PART2);
            assertThat(r.usage().promptTokens()).as("input + cache read + cache write").isEqualTo(921);
            assertThat(r.usage().uncachedPromptTokens()).isEqualTo(21);
            assertThat(r.usage().cacheReadTokens()).isEqualTo(800);
            assertThat(r.usage().cacheWriteTokens()).isEqualTo(100);
            assertThat(r.usage().totalTokens()).isEqualTo(930);
        });
    }

    // ── stream: native SSE → AnthropicChatModel.stream → mapChunk (→ the controller's accumulator) ──────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream control: text deltas in order, one finishing chunk carrying the usage")
    void streamTextOnly(String model) {
        upstream.stream("s_text", Ending.CLEAN, start(USAGE_START), blockStartText(0), textDelta(0, PART1),
                textDelta(0, PART2), blockStop(0), messageDelta("end_turn", 9), messageStop());
        sdk(provider -> assertFinished(collect(provider.stream(request("s_text", model))), PART1 + PART2, "stop", 21, 9));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream: thinking and signature deltas never reach content; the answer and the terminal event do")
    void streamThinkingThenText(String model) {
        upstream.stream("s_thinking", Ending.CLEAN, start(USAGE_START), ping(), blockStartThinking(0),
                thinkingDelta(0, REASONING), signatureDelta(0, SIGNATURE), blockStop(0), blockStartText(1),
                textDelta(1, PART1), textDelta(1, PART2), blockStop(1), messageDelta("end_turn", 9), messageStop());
        sdk(provider -> {
            Streamed s = collect(provider.stream(request("s_thinking", model)));
            assertThat(s.content()).as("baseline streamed the reasoning into content").doesNotContain(REASONING)
                    .doesNotContain(SIGNATURE);
            assertFinished(s, PART1 + PART2, "stop", 21, 9);
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream: two text blocks - both, in order, nothing repeated")
    void streamMultipleTextBlocks(String model) {
        upstream.stream("s_multi", Ending.CLEAN, start(USAGE_START), blockStartText(0), textDelta(0, PART1),
                blockStop(0), blockStartText(1), textDelta(1, PART2), blockStop(1), messageDelta("end_turn", 9),
                messageStop());
        sdk(provider -> assertFinished(collect(provider.stream(request("s_multi", model))), PART1 + PART2, "stop", 21, 9));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream: thinking spent the budget - no content, finish length, usage, truncation count")
    void streamThinkingOnlyTruncated(String model) {
        upstream.stream("s_thinking_only", Ending.CLEAN, start(USAGE_START), blockStartThinking(0),
                thinkingDelta(0, REASONING), blockStop(0), messageDelta("max_tokens", 9), messageStop());
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        sdk(meters, provider -> assertFinished(collect(provider.stream(request("s_thinking_only", model))),
                "", "length", 21, 9));
        assertThat(meters.counter("gateway.provider.truncations", "provider", "anthropic", "reason", "max_tokens").count())
                .isEqualTo(1.0);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream: prompt-cache usage on message_start reaches the finishing chunk normalized")
    void streamThinkingKeepsCacheAccounting(String model) {
        upstream.stream("s_cache", Ending.CLEAN, start(CACHE_USAGE_START), blockStartThinking(0),
                thinkingDelta(0, REASONING), signatureDelta(0, SIGNATURE), blockStop(0), blockStartText(1),
                textDelta(1, PART2), blockStop(1), messageDelta("end_turn", 9), messageStop());
        sdk(provider -> {
            Streamed s = collect(provider.stream(request("s_cache", model)));
            assertFinished(s, PART2, "stop", 921, 9);
            ChatChunk last = s.finishing().get(0);
            assertThat(last.usage().cacheReadTokens()).isEqualTo(800);
            assertThat(last.usage().cacheWriteTokens()).isEqualTo(100);
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream: message_delta re-carries the previous blocks in the SDK; their text is not sent twice")
    void streamMessageDeltaCarriesNoText(String model) {
        // No content_block_stop before message_delta (an upstream that skipped it): Spring AI 1.1.8's
        // StreamHelper keeps the last delta's blocks on the message_delta event.
        upstream.stream("s_carry", Ending.CLEAN, start(USAGE_START), blockStartText(0), textDelta(0, PART2),
                messageDelta("end_turn", 9), messageStop());
        sdk(provider -> assertFinished(collect(provider.stream(request("s_carry", model))), PART2, "stop", 21, 9));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream: a streamed redacted_thinking block is refused by the SDK - an error, never a clean ending")
    void streamRedactedIsRefusedNotFinished(String model) {
        upstream.stream("s_redacted", Ending.CLEAN, start(USAGE_START), blockStartRedacted(0, REDACTED), blockStop(0),
                blockStartText(1), textDelta(1, PART2), blockStop(1), messageDelta("end_turn", 9), messageStop());
        sdk(provider -> {
            Streamed s = collect(provider.stream(request("s_redacted", model)));
            assertThat(s.error()).as("the recorded SDK limitation: decoding refuses the block").isNotNull()
                    .isInstanceOf(GatewayException.class);
            assertThat(s.finishing()).as("no finish_reason: the controller reports truncation, not success").isEmpty();
            assertThat(s.content()).doesNotContain(REDACTED);
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream: an upstream cut mid-answer stays unfinished - no invented finish, no usage")
    void streamInterruptedMidAnswer(String model) {
        upstream.stream("s_cut_text", Ending.ABORT, start(USAGE_START), blockStartText(0),
                textDelta(0, "Working throug"));
        sdk(provider -> assertUnfinished(collect(provider.stream(request("s_cut_text", model))), "Working throug"));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream: an upstream cut mid-thinking stays unfinished and leaks no reasoning")
    void streamInterruptedMidThinking(String model) {
        upstream.stream("s_cut_thinking", Ending.ABORT, start(USAGE_START), blockStartThinking(0),
                thinkingDelta(0, REASONING));
        sdk(provider -> assertUnfinished(collect(provider.stream(request("s_cut_thinking", model))), ""));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    @DisplayName("stream: cancelling the gateway's subscription closes the upstream connection")
    void streamCancellationReachesTheUpstream(String model) throws InterruptedException {
        List<String[]> events = new ArrayList<>(List.of(start(USAGE_START), blockStartText(0), textDelta(0, "a")));
        for (int i = 0; i < 100; i++) events.add(textDelta(0, "b"));
        upstream.stream("s_slow", Ending.SLOW, events.toArray(new String[0][]));
        CountDownLatch refused = upstream.armSlow();
        sdk(provider -> {
            List<ChatChunk> first = provider.stream(request("s_slow", model)).take(3)
                    .collectList().block(Duration.ofSeconds(15));
            assertThat(first).hasSize(3);
        });
        assertThat(refused.await(15, TimeUnit.SECONDS))
                .as("after cancel, the upstream's next writes are refused: the connection was released, not drained")
                .isTrue();
    }

    // ── the fallback: a response without the SDK's typed record (built by hand, not by the SDK) ─────────

    @Test
    @DisplayName("without the native record, the SDK's per-block properties decide: signature/data blocks are reasoning")
    void handBuiltResponseFallsBackToBlockProperties() {
        ChatGenerationMetadata end = ChatGenerationMetadata.builder().finishReason("end_turn").build();
        ChatResponse handBuilt = new ChatResponse(List.of(
                new Generation(AssistantMessage.builder().content(REASONING)
                        .properties(Map.of("signature", SIGNATURE)).build(), end),
                new Generation(new AssistantMessage(PART1), end),
                new Generation(AssistantMessage.builder().properties(Map.of("data", REDACTED)).build(), end),
                new Generation(new AssistantMessage(PART2), end)));
        ChatCompletionResponse r = AnthropicProvider.mapResponse(handBuilt, "claude-haiku-5-5");
        assertThat(answer(r)).isEqualTo(PART1 + PART2);
        assertThat(r.choices().get(0).finishReason()).isEqualTo("stop");
    }

    // ── assertions ────────────────────────────────────────────────────────────────────────────────────

    private static String answer(ChatCompletionResponse r) {
        return r.choices().get(0).message().content();
    }

    private static void assertFinished(Streamed s, String answer, String finish, int prompt, int completion) {
        assertThat(s.error()).as("a complete native stream ends cleanly").isNull();
        assertThat(s.content()).isEqualTo(answer);
        assertThat(s.finishing()).as("exactly one finishing chunk").hasSize(1);
        ChatChunk last = s.finishing().get(0);
        assertThat(last.choices().get(0).finishReason()).isEqualTo(finish);
        assertThat(last.usage()).as("usage rides the finishing chunk").isNotNull();
        assertThat(last.usage().promptTokens()).isEqualTo(prompt);
        assertThat(last.usage().completionTokens()).isEqualTo(completion);
        assertThat(s.chunks().stream().filter(c -> c != last).allMatch(c -> c.usage() == null))
                .as("interim chunks stay usage-free").isTrue();
        // what the controller assembles for the ledger, the cache gate and the client's [DONE]
        StreamAccumulator acc = new StreamAccumulator();
        s.chunks().forEach(acc::add);
        assertThat(acc.isComplete()).isTrue();
        ChatCompletionResponse assembled = acc.toResponse();
        assertThat(Objects.requireNonNullElse(answer(assembled), "")).isEqualTo(answer);
        assertThat(assembled.usage().promptTokens()).isEqualTo(prompt);
        assertThat(assembled.usage().completionTokens()).isEqualTo(completion);
    }

    private static void assertUnfinished(Streamed s, String partial) {
        assertThat(s.content()).isEqualTo(partial).doesNotContain(REASONING);
        assertThat(s.finishing()).as("an interrupted upstream must not look finished").isEmpty();
        assertThat(s.chunks().stream().allMatch(c -> c.usage() == null)).isTrue();
        StreamAccumulator acc = new StreamAccumulator();
        s.chunks().forEach(acc::add);
        assertThat(acc.isComplete()).as("the controller sends upstream_stream_truncated, not [DONE]").isFalse();
        if (s.error() != null) assertThat(s.error()).isInstanceOf(GatewayException.class);
    }

    private record Streamed(List<ChatChunk> chunks, Throwable error) {
        String content() {
            return chunks.stream().map(c -> c.choices().get(0).delta().content()).filter(Objects::nonNull)
                    .collect(Collectors.joining());
        }

        List<ChatChunk> finishing() {
            return chunks.stream().filter(c -> c.choices().get(0).finishReason() != null).toList();
        }
    }

    private static Streamed collect(Flux<ChatChunk> flux) {
        List<ChatChunk> chunks = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        flux.doOnNext(chunks::add)
                .onErrorResume(e -> {
                    error.set(e);
                    return Flux.empty();
                })
                .blockLast(Duration.ofSeconds(15));
        return new Streamed(List.copyOf(chunks), error.get());
    }

    // ── the SDK, built the way the gateway builds it ─────────────────────────────────────────────────────

    private static void sdk(Consumer<AnthropicProvider> body) {
        sdk(null, body);
    }

    private static void sdk(SimpleMeterRegistry meters, Consumer<AnthropicProvider> body) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        HttpMessageConvertersAutoConfiguration.class, RestClientAutoConfiguration.class,
                        WebClientAutoConfiguration.class, SpringAiRetryAutoConfiguration.class,
                        ToolCallingAutoConfiguration.class, AnthropicChatAutoConfiguration.class))
                .withUserConfiguration(ProviderTemperatureDefaultsConfig.class)
                .withPropertyValues("spring.ai.retry.max-attempts=1",
                        "spring.ai.anthropic.api-key=sentinel-not-a-key",
                        "spring.ai.anthropic.base-url=" + upstream.baseUrl())
                .run(ctx -> {
                    AnthropicProvider provider = new AnthropicProvider(ctx.getBean(AnthropicChatModel.class),
                            new ProviderExceptionMapper(List.of(new AnthropicExceptionStrategy())),
                            new TokenEstimator(64));
                    if (meters != null) provider.setMeters(meters);
                    body.accept(provider);
                });
    }

    private static ChatCompletionRequest request(String fixture, String model) {
        return new ChatCompletionRequest(model, List.of(new ChatMessage("user", "fixture=" + fixture)), 64, null, false);
    }

    // ── native Messages bytes ───────────────────────────────────────────────────────────────────────────

    private static final String USAGE = "{\"input_tokens\":21,\"output_tokens\":9}";
    private static final String CACHE_USAGE = "{\"input_tokens\":21,\"cache_read_input_tokens\":800,"
            + "\"cache_creation_input_tokens\":100,\"output_tokens\":9}";
    private static final String USAGE_START = "{\"input_tokens\":21,\"output_tokens\":1}";
    private static final String CACHE_USAGE_START = "{\"input_tokens\":21,\"cache_read_input_tokens\":800,"
            + "\"cache_creation_input_tokens\":100,\"output_tokens\":1}";

    private static String q(String s) {
        try {
            return JSON.writeValueAsString(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String message(String stopReason, String usage, String... blocks) {
        return "{\"id\":\"msg_pb1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"{{model}}\",\"content\":["
                + String.join(",", blocks) + "],\"stop_reason\":" + q(stopReason)
                + ",\"stop_sequence\":null,\"usage\":" + usage + "}";
    }

    private static String text(String t) {
        return "{\"type\":\"text\",\"text\":" + q(t) + "}";
    }

    private static String thinking(String t, String signature) {
        return "{\"type\":\"thinking\",\"thinking\":" + q(t) + ",\"signature\":" + q(signature) + "}";
    }

    private static String redacted(String data) {
        return "{\"type\":\"redacted_thinking\",\"data\":" + q(data) + "}";
    }

    private static String[] start(String usage) {
        return new String[]{"message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_pb1s\","
                + "\"type\":\"message\",\"role\":\"assistant\",\"model\":\"{{model}}\",\"content\":[],"
                + "\"stop_reason\":null,\"stop_sequence\":null,\"usage\":" + usage + "}}"};
    }

    private static String[] ping() {
        return new String[]{"ping", "{\"type\":\"ping\"}"};
    }

    private static String[] blockStartText(int index) {
        return new String[]{"content_block_start", "{\"type\":\"content_block_start\",\"index\":" + index
                + ",\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"};
    }

    private static String[] blockStartThinking(int index) {
        return new String[]{"content_block_start", "{\"type\":\"content_block_start\",\"index\":" + index
                + ",\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}}"};
    }

    private static String[] blockStartRedacted(int index, String data) {
        return new String[]{"content_block_start", "{\"type\":\"content_block_start\",\"index\":" + index
                + ",\"content_block\":{\"type\":\"redacted_thinking\",\"data\":" + q(data) + "}}"};
    }

    private static String[] textDelta(int index, String t) {
        return new String[]{"content_block_delta", "{\"type\":\"content_block_delta\",\"index\":" + index
                + ",\"delta\":{\"type\":\"text_delta\",\"text\":" + q(t) + "}}"};
    }

    private static String[] thinkingDelta(int index, String t) {
        return new String[]{"content_block_delta", "{\"type\":\"content_block_delta\",\"index\":" + index
                + ",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":" + q(t) + "}}"};
    }

    private static String[] signatureDelta(int index, String signature) {
        return new String[]{"content_block_delta", "{\"type\":\"content_block_delta\",\"index\":" + index
                + ",\"delta\":{\"type\":\"signature_delta\",\"signature\":" + q(signature) + "}}"};
    }

    private static String[] blockStop(int index) {
        return new String[]{"content_block_stop", "{\"type\":\"content_block_stop\",\"index\":" + index + "}"};
    }

    private static String[] messageDelta(String stopReason, int outputTokens) {
        return new String[]{"message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":" + q(stopReason)
                + ",\"stop_sequence\":null},\"usage\":{\"output_tokens\":" + outputTokens + "}}"};
    }

    private static String[] messageStop() {
        return new String[]{"message_stop", "{\"type\":\"message_stop\"}"};
    }

    enum Ending { CLEAN, ABORT, SLOW }

    /**
     * A loopback native Messages endpoint writing EXACT bytes: a raw socket rather than an HTTP server
     * library so a stream can be cut without its terminating chunk (a real mid-stream disconnect) and a
     * write after the client let go is observable. The fixture is chosen by {@code fixture=<name>} in the
     * prompt; {@code {{model}}} in a fixture becomes the requested model.
     */
    static final class NativeMessages implements AutoCloseable {

        private record Script(String syncBody, List<String[]> events, Ending ending) {}

        private static final Pattern FIXTURE = Pattern.compile("fixture=([a-z_0-9]+)");
        private static final Pattern MODEL = Pattern.compile("\"model\"\\s*:\\s*\"([^\"]+)\"");

        private final ServerSocket server;
        private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "native-messages");
            t.setDaemon(true);
            return t;
        });
        private final Map<String, Script> scripts = new ConcurrentHashMap<>();
        private volatile CountDownLatch slowRefused = new CountDownLatch(1);

        NativeMessages() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            workers.submit(this::acceptLoop);
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        void sync(String name, String body) {
            scripts.put(name, new Script(body, null, Ending.CLEAN));
        }

        void stream(String name, Ending ending, String[]... events) {
            scripts.put(name, new Script(null, List.of(events), ending));
        }

        CountDownLatch armSlow() {
            slowRefused = new CountDownLatch(1);
            return slowRefused;
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException ignored) {
                // closing a loopback listener
            }
            workers.shutdownNow();
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    workers.submit(() -> serve(socket));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void serve(Socket socket) {
            try (socket) {
                socket.setSoTimeout(15_000);
                InputStream in = new BufferedInputStream(socket.getInputStream());
                Map<String, String> headers = readHead(in);
                String body = new String(readBody(in, headers), StandardCharsets.UTF_8);
                Matcher f = FIXTURE.matcher(body);
                Matcher m = MODEL.matcher(body);
                Script script = f.find() ? scripts.get(f.group(1)) : null;
                String model = m.find() ? m.group(1) : "unknown";
                OutputStream out = socket.getOutputStream();
                boolean streaming = body.contains("\"stream\":true");
                if (script == null || (streaming ? script.events() == null : script.syncBody() == null)) {
                    byte[] err = "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"no fixture\"}}"
                            .getBytes(StandardCharsets.UTF_8);
                    out.write(("HTTP/1.1 500 Internal Server Error\r\nContent-Type: application/json\r\nContent-Length: "
                            + err.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(err);
                    out.flush();
                    return;
                }
                if (!streaming) {
                    byte[] json = script.syncBody().replace("{{model}}", model).getBytes(StandardCharsets.UTF_8);
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + json.length
                            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(json);
                    out.flush();
                    return;
                }
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n"
                        + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                List<String[]> events = script.events();
                for (int i = 0; i < events.size(); i++) {
                    String frame = "event: " + events.get(i)[0] + "\ndata: "
                            + events.get(i)[1].replace("{{model}}", model) + "\n\n";
                    try {
                        writeChunk(out, frame.getBytes(StandardCharsets.UTF_8));
                    } catch (IOException refused) {
                        if (script.ending() == Ending.SLOW) slowRefused.countDown();
                        return;
                    }
                    if (script.ending() == Ending.SLOW && i >= 2) Thread.sleep(100);
                }
                if (script.ending() == Ending.ABORT) return;   // no terminating chunk: the connection just ends
                out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } catch (IOException | InterruptedException e) {
                // the client went away, or the fixture is shutting down
            }
        }

        private static void writeChunk(OutputStream out, byte[] data) throws IOException {
            out.write((Integer.toHexString(data.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(data);
            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        private static Map<String, String> readHead(InputStream in) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int b;
            int matched = 0;
            byte[] end = {'\r', '\n', '\r', '\n'};
            while (matched < 4 && (b = in.read()) != -1) {
                head.write(b);
                matched = b == end[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
            }
            Map<String, String> headers = new ConcurrentHashMap<>();
            String[] lines = head.toString(StandardCharsets.US_ASCII).split("\r\n");
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(colon + 1).trim());
                }
            }
            return headers;
        }

        private static byte[] readBody(InputStream in, Map<String, String> headers) throws IOException {
            if (headers.containsKey("content-length")) {
                return in.readNBytes(Integer.parseInt(headers.get("content-length")));
            }
            if (headers.getOrDefault("transfer-encoding", "").toLowerCase(Locale.ROOT).contains("chunked")) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                while (true) {
                    String sizeLine = readLine(in);
                    int semicolon = sizeLine.indexOf(';');
                    int size = Integer.parseInt((semicolon >= 0 ? sizeLine.substring(0, semicolon) : sizeLine).trim(), 16);
                    if (size == 0) {
                        while (!readLine(in).isEmpty()) {
                            // trailers
                        }
                        return body.toByteArray();
                    }
                    body.write(in.readNBytes(size));
                    readLine(in);
                }
            }
            return new byte[0];
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1 && b != '\n') {
                if (b != '\r') line.write(b);
            }
            return line.toString(StandardCharsets.US_ASCII);
        }
    }
}
