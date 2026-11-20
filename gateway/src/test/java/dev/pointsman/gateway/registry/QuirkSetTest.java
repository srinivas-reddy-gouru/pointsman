package dev.pointsman.gateway.registry;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The closed-set contract: every known quirk parses to its enum, and anything unknown — key or
 * value — REFUSES with the menu of allowed values. A typo'd quirk silently no-oping is the failure
 * mode this design forbids (the operator believes the quirk is active; the provider gets
 * spec-violating requests).
 */
class QuirkSetTest {

    @Test
    void emptyOrNullQuirksMeanTheOpenAiDefaults() {
        assertThat(QuirkSet.parse(null)).isEqualTo(QuirkSet.DEFAULTS);
        assertThat(QuirkSet.parse(Map.of())).isEqualTo(QuirkSet.DEFAULTS);
        assertThat(QuirkSet.DEFAULTS.maxTokensField()).isEqualTo(QuirkSet.MaxTokensField.MAX_TOKENS);
        assertThat(QuirkSet.DEFAULTS.streamUsage()).isEqualTo(QuirkSet.StreamUsage.NONE);
        assertThat(QuirkSet.DEFAULTS.reasoningField()).isEqualTo(QuirkSet.ReasoningField.NONE);
        assertThat(QuirkSet.DEFAULTS.systemRole()).isEqualTo(QuirkSet.SystemRole.SYSTEM);
        assertThat(QuirkSet.DEFAULTS.temperatureClamp()).isNull();
        assertThat(QuirkSet.DEFAULTS.errorGrammar()).isEqualTo(QuirkSet.ErrorGrammar.OPENAI);
        assertThat(QuirkSet.DEFAULTS.reasoningTokens())
                .as("included_in_completion is OpenAI's own dialect - the default must be a "
                        + "no-op for OpenAI-shaped providers")
                .isEqualTo(QuirkSet.ReasoningTokens.INCLUDED_IN_COMPLETION);
    }

    @Test
    void everyKnownQuirkParsesFromItsWireValue() {
        QuirkSet parsed = QuirkSet.parse(Map.of(
                "maxTokensField", "max_completion_tokens",
                "streamUsage", "stream_options",
                "reasoningField", "reasoning_content",
                "systemRole", "prepend_user",
                "temperatureClamp", List.of(0.0, 1.5),
                "errorGrammar", "google",
                "reasoningTokens", "excluded_from_completion"));

        assertThat(parsed.maxTokensField()).isEqualTo(QuirkSet.MaxTokensField.MAX_COMPLETION_TOKENS);
        assertThat(parsed.streamUsage()).isEqualTo(QuirkSet.StreamUsage.STREAM_OPTIONS);
        assertThat(parsed.reasoningField()).isEqualTo(QuirkSet.ReasoningField.REASONING_CONTENT);
        assertThat(parsed.systemRole()).isEqualTo(QuirkSet.SystemRole.PREPEND_USER);
        assertThat(parsed.temperatureClamp()).isEqualTo(new QuirkSet.TemperatureClamp(0.0, 1.5));
        assertThat(parsed.errorGrammar()).isEqualTo(QuirkSet.ErrorGrammar.GOOGLE);
        assertThat(parsed.reasoningTokens())
                .isEqualTo(QuirkSet.ReasoningTokens.EXCLUDED_FROM_COMPLETION);
        assertThat(QuirkSet.parse(Map.of("systemRole", "developer")).systemRole())
                .isEqualTo(QuirkSet.SystemRole.DEVELOPER);
    }

    @Test
    void anUnknownQuirkKeyRefusesToParse() {
        assertThatThrownBy(() -> QuirkSet.parse(Map.of("maxTokenField", "max_tokens")))   // typo'd key
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unknown quirk 'maxTokenField'")
                .hasMessageContaining("CLOSED")
                .hasMessageContaining("reasoningTokens");   // the menu grows with the set
    }

    @Test
    void anUnknownQuirkValueRefusesToParseAndNamesTheMenu() {
        assertThatThrownBy(() -> QuirkSet.parse(Map.of("systemRole", "sytem")))           // typo'd value
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unknown value 'sytem'")
                .hasMessageContaining("system")
                .hasMessageContaining("developer")
                .hasMessageContaining("prepend_user");
    }

    @Test
    void temperatureClampMustBeATwoNumberArrayWithMinBelowMax() {
        assertThatThrownBy(() -> QuirkSet.parse(Map.of("temperatureClamp", "0..1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("two-number array");
        assertThatThrownBy(() -> QuirkSet.parse(Map.of("temperatureClamp", List.of(0.0))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> QuirkSet.parse(Map.of("temperatureClamp", List.of(2.0, 1.0))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("min > max");
    }

    @Test
    void integerClampBoundsFromJsonParseFine() {
        // JSONB numbers may deserialize as Integer, not Double — both must work.
        QuirkSet parsed = QuirkSet.parse(Map.of("temperatureClamp", List.of(0, 2)));
        assertThat(parsed.temperatureClamp()).isEqualTo(new QuirkSet.TemperatureClamp(0.0, 2.0));
    }
}
