package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * M-ANTHROPIC-SENDS-WHAT-ADMISSION-RESERVED. The adapter used to fill Anthropic's required
 * max_tokens with its own constant (4096) while the estimator reserved its own default (512)
 * for the same request: a tenant near its ceiling was admitted on 512 and could consume 4096.
 * Both numbers now come from the estimator, so there is nothing to disagree; this pin holds
 * the adapter to the estimator's number whatever it is configured to, and holds the shipped
 * default to the side the ruling chose.
 */
class AnthropicDefaultAgreesWithAdmissionTest {

    @Test
    @DisplayName("the cap sent when the caller omits max_tokens is exactly what admission reserved")
    void theAdapterSendsTheEstimatorsNumber() {
        TokenEstimator estimator = new TokenEstimator(777);
        AnthropicProvider provider = new AnthropicProvider(
                mock(AnthropicChatModel.class), mock(ProviderExceptionMapper.class), estimator);
        assertThat(provider.defaultMaxTokens()).isEqualTo(estimator.defaultOutputTokens()).isEqualTo(777);
    }

    @Test
    @DisplayName("the shipped default moved to the reservation side: 4096, never a number Anthropic could exceed")
    void theShippedDefaultIsTheCapNotTheOldEstimate() throws Exception {
        // Read the constructor Spring actually uses. Reflection order is unspecified,
        // and fixture overloads deliberately have no injected configuration annotations.
        var wired = java.util.Arrays.stream(TokenEstimator.class.getConstructors())
                .filter(c -> c.isAnnotationPresent(org.springframework.beans.factory.annotation.Autowired.class))
                .toList();
        assertThat(wired).hasSize(1);
        var ctor = wired.getFirst();
        String spec = ctor.getParameters()[0]
                .getAnnotation(org.springframework.beans.factory.annotation.Value.class).value();
        assertThat(spec).endsWith(":4096}");
    }
}
