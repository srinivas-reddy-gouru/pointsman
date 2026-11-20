package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import dev.pointsman.gateway.config.RoutingProperties;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link RequestProfile} — the request-signal extractor for smart routing and bandit features. */
class RequestProfileTest {

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────

    private static ChatMessage text(String role, String content) {
        return new ChatMessage(role, content);
    }

    private static ChatMessage imageOnly(String role) {
        return new ChatMessage(role, null, List.of(ContentPart.image("http://example.com/img.png")));
    }

    /** ChatCompletionRequest with model="ignored", no maxTokens/temperature, not streaming. */
    private static ChatCompletionRequest req(ChatMessage... messages) {
        return new ChatCompletionRequest("ignored", List.of(messages), null, null, false);
    }

    private static String chars(int n) {
        return "x".repeat(n);
    }

    // ── Token estimation ─────────────────────────────────────────────────────────────────────────

    @Nested
    class TokenEstimation {
        @Test
        void estimatesFromCharacterCount() {
            // 400 chars across messages → 400/4 = 100 tokens
            RequestProfile p = RequestProfile.of(req(
                    text("user", chars(200)),
                    text("assistant", chars(200))));
            assertThat(p.estimatedTokens()).isEqualTo(100);
        }

        @Test
        void sumsAcrossAllMessages() {
            RequestProfile p = RequestProfile.of(req(
                    text("system", chars(400)),
                    text("user", chars(400)),
                    text("assistant", chars(400))));
            assertThat(p.estimatedTokens()).isEqualTo(300);
        }

        @Test
        void nullContentCountsAsZero() {
            RequestProfile p = RequestProfile.of(req(text("user", null)));
            assertThat(p.estimatedTokens()).isGreaterThanOrEqualTo(1);  // min-guard of 1
        }

        @Test
        void emptyMessagesYieldsMinimumTokens() {
            RequestProfile p = RequestProfile.of(req());
            assertThat(p.estimatedTokens()).isEqualTo(1);               // min-guard of 1
        }

        @Test
        void nullMessagesListYieldsMinimumTokens() {
            ChatCompletionRequest nullMsgs = new ChatCompletionRequest("gpt-4o-mini", null, null, null, false);
            RequestProfile p = RequestProfile.of(nullMsgs);
            assertThat(p.estimatedTokens()).isEqualTo(1);
        }
    }

    // ── Message count ────────────────────────────────────────────────────────────────────────────

    @Nested
    class MessageCount {
        @Test
        void countsAllMessages() {
            RequestProfile p = RequestProfile.of(req(
                    text("system", "S"), text("user", "U"), text("assistant", "A")));
            assertThat(p.messageCount()).isEqualTo(3);
        }

        @Test
        void emptyMessageListIsZero() {
            assertThat(RequestProfile.of(req()).messageCount()).isEqualTo(0);
        }
    }

    // ── Signal detection ─────────────────────────────────────────────────────────────────────────

    @Nested
    class Signals {
        @Test
        void detectsSystemPrompt() {
            RequestProfile p = RequestProfile.of(req(
                    text("system", "You are helpful."),
                    text("user", "Hi")));
            assertThat(p.hasSystemPrompt()).isTrue();
        }

        @Test
        void noSystemPromptWhenAbsent() {
            RequestProfile p = RequestProfile.of(req(text("user", "Hi")));
            assertThat(p.hasSystemPrompt()).isFalse();
        }

        @Test
        void systemRoleIsCaseInsensitive() {
            RequestProfile p = RequestProfile.of(req(text("SYSTEM", "instructions")));
            assertThat(p.hasSystemPrompt()).isTrue();
        }

        @Test
        void detectsImagesInContentParts() {
            RequestProfile p = RequestProfile.of(req(imageOnly("user")));
            assertThat(p.hasImages()).isTrue();
        }

        @Test
        void noImagesWhenOnlyText() {
            RequestProfile p = RequestProfile.of(req(text("user", "Describe this.")));
            assertThat(p.hasImages()).isFalse();
        }
    }

    // ── Mode inference ───────────────────────────────────────────────────────────────────────────

    @Nested
    class ModeInference {

        @Test
        void shortSingleTurnMessageIsCost() {
            // 40 chars → 10 tokens, 1 message, no system, no images → COST
            RequestProfile p = RequestProfile.of(req(text("user", chars(40))));
            assertThat(p.suggestedMode()).isEqualTo(RoutingMode.COST);
        }

        @Test
        void mediumTokenCountIsBalanced() {
            // 2000 chars → 500 tokens, exactly at BALANCED threshold
            RequestProfile p = RequestProfile.of(req(text("user", chars(2000))));
            assertThat(p.suggestedMode()).isEqualTo(RoutingMode.BALANCED);
        }

        @Test
        void threeOrMoreMessagesIsBalanced() {
            RequestProfile p = RequestProfile.of(req(
                    text("user", "hi"), text("assistant", "hello"), text("user", "thanks")));
            assertThat(p.suggestedMode()).isEqualTo(RoutingMode.BALANCED);
        }

        @Test
        void systemPromptAloneIsBalanced() {
            RequestProfile p = RequestProfile.of(req(
                    text("system", "Be helpful."),
                    text("user", "hi")));
            assertThat(p.suggestedMode()).isEqualTo(RoutingMode.BALANCED);
        }

        @Test
        void longTokenCountIsQuality() {
            // 8000 chars → 2000 tokens, at QUALITY threshold
            RequestProfile p = RequestProfile.of(req(text("user", chars(8000))));
            assertThat(p.suggestedMode()).isEqualTo(RoutingMode.QUALITY);
        }

        @Test
        void sixOrMoreMessagesIsQuality() {
            RequestProfile p = RequestProfile.of(req(
                    text("user", "1"), text("assistant", "2"),
                    text("user", "3"), text("assistant", "4"),
                    text("user", "5"), text("assistant", "6")));
            assertThat(p.suggestedMode()).isEqualTo(RoutingMode.QUALITY);
        }

        @Test
        void imageRequestIsAlwaysQuality() {
            RequestProfile p = RequestProfile.of(req(imageOnly("user")));
            assertThat(p.suggestedMode()).isEqualTo(RoutingMode.QUALITY);
        }

        @Test
        void imageOverridesShortContent() {
            // Image message with no text content → QUALITY despite zero tokens
            ChatMessage mixed = new ChatMessage("user", "What is this?", List.of(
                    ContentPart.text("What is this?"),
                    ContentPart.image("http://example.com/img.png")));
            RequestProfile p = RequestProfile.of(
                    new ChatCompletionRequest("ignored", List.of(mixed), null, null, false));
            assertThat(p.suggestedMode()).isEqualTo(RoutingMode.QUALITY);
            assertThat(p.hasImages()).isTrue();
        }

        @ParameterizedTest
        @CsvSource({
                "100,  1, false, false, COST",       // short, simple
                "499,  2, false, false, COST",        // just below balanced token threshold
                "500,  1, false, false, BALANCED",    // exactly at token threshold
                "501,  1, false, false, BALANCED",    // just above
                "100,  3, false, false, BALANCED",    // msg count threshold
                "100,  1, true,  false, BALANCED",    // system prompt alone
                "1990, 5, false, false, BALANCED",    // just below quality thresholds (5 "ok" msgs add 8 chars → 7968 total → 1992 tokens)
                "2000, 1, false, false, QUALITY",     // token quality threshold
                "100,  6, false, false, QUALITY",     // msg count quality threshold
        })
        void modeInferenceCoversBoundaryConditions(int tokens, int msgs, boolean hasSystem,
                                                   boolean hasImage, RoutingMode expected) {
            String content = chars(tokens * 4);    // estimation: chars / 4
            ChatMessage[] messages = buildMessages(msgs, content, hasSystem);
            RequestProfile p = RequestProfile.of(
                    new ChatCompletionRequest("ignored", List.of(messages), null, null, false));
            assertThat(p.suggestedMode()).isEqualTo(expected);
        }

        private static ChatMessage[] buildMessages(int count, String content, boolean addSystem) {
            var list = new ArrayList<ChatMessage>();
            if (addSystem) {
                list.add(text("system", "Be helpful."));
                count--;
            }
            for (int i = 0; i < Math.max(0, count); i++) {
                list.add(text(i % 2 == 0 ? "user" : "assistant", i == 0 ? content : "ok"));
            }
            return list.toArray(new ChatMessage[0]);
        }
    }

    // ── RoutingMode.parse ─────────────────────────────────────────────────────────────────────────

    @Nested
    class RoutingModeParse {
        @ParameterizedTest
        @CsvSource({"cost, COST", "COST, COST", "Cost, COST",
                "balanced, BALANCED", "BALANCED, BALANCED",
                "quality, QUALITY", "QUALITY, QUALITY"})
        void parsesValidValues(String input, RoutingMode expected) {
            assertThat(RoutingMode.parse(input)).isEqualTo(expected);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "  ", "ultra", "fast", "unknown"})
        void returnsNullForUnknownOrBlank(String input) {
            assertThat(RoutingMode.parse(input)).isNull();
        }

        @Test
        void returnsNullForNull() {
            assertThat(RoutingMode.parse(null)).isNull();
        }
    }

    // ── RoutingProperties.tierFor ────────────────────────────────────────────────────────────────

    @Nested
    class TierForMode {
        @Test
        void costUsesDefaultTier() {
            assertThat(routing("economy", "chat-smart", "frontier").tierFor(RoutingMode.COST))
                    .isEqualTo("economy");
        }

        @Test
        void balancedUsesBalancedTier() {
            assertThat(routing("economy", "chat-smart", "frontier").tierFor(RoutingMode.BALANCED))
                    .isEqualTo("chat-smart");
        }

        @Test
        void qualityUsesQualityTier() {
            assertThat(routing("economy", "chat-smart", "frontier").tierFor(RoutingMode.QUALITY))
                    .isEqualTo("frontier");
        }

        @Test
        void balancedFallsBackToDefaultTierWhenMissing() {
            assertThat(routing("economy", null, null).tierFor(RoutingMode.BALANCED))
                    .isEqualTo("economy");
        }

        @Test
        void qualityFallsBackToBalancedThenDefault() {
            assertThat(routing("economy", "chat-smart", null).tierFor(RoutingMode.QUALITY))
                    .isEqualTo("chat-smart");

            assertThat(routing("economy", null, null).tierFor(RoutingMode.QUALITY))
                    .isEqualTo("economy");
        }

        @Test
        void returnsNullWhenNoTiersConfigured() {
            RoutingProperties props = routing(null, null, null);
            assertThat(props.tierFor(RoutingMode.COST)).isNull();
            assertThat(props.tierFor(RoutingMode.BALANCED)).isNull();
            assertThat(props.tierFor(RoutingMode.QUALITY)).isNull();
        }

        private static RoutingProperties routing(String def, String bal, String qual) {
            return new RoutingProperties(List.of(), "openai", Map.of(), def, bal, qual, false, Map.of());
        }
    }
}
