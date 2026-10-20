package dev.pointsman.gateway.tenancy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.proxy.NativeUsageCapture;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AO-R2 (trust completion, 20 Oct 2026) at the one pricing function: an untrusted booking never prices below the
 * attempt's admitted money, a trusted usage always prices exactly, and the floor is the gateway's booking rule - never
 * part of the usage a client or a cache sees. Prices: input 1.0, cache read 0.1, cache write 1.25, output 2.0 per 1k
 * (the review's illustrative rates).
 */
class UntrustedBookingFloorTest {

    static final String M = "cached-model";
    static final RegistrySnapshot PRICES = new RegistrySnapshot(1L, Map.of(M, new RegistrySnapshot.ModelEntry("p", M,
            new BigDecimal("1.0"), new BigDecimal("2.0"), 200000, 8192, Map.of(), null, null, List.of(), null, null, null,
            null, null, new BigDecimal("0.1"), new BigDecimal("1.25"))), Map.of(), Map.of(), Map.of());

    /** The review's example: 40 reserved prompt tokens and 256 reserved output tokens at full rates. */
    static final BigDecimal RESERVED = new BigDecimal("0.552000");

    static Usage reviewExample() {
        // input 0, output -1 (invalid), cache read 40: the reinterpretation keeps the read; the floor raises output to 256
        Usage reinterpreted = new Usage(40, 0, 40, 0, 40, 0).unverifiedBecause("negative_count: output_tokens=negative_count");
        return NativeUsageCapture.floorToAdmitted(reinterpreted, 40L, 256L, RESERVED);
    }

    @Test
    void tokensAloneMeetTheFloorButTheMoneyWouldNot() {
        Usage tokensOnly = NativeUsageCapture.floorToAdmitted(
                new Usage(40, 0, 40, 0, 40, 0).unverifiedBecause("negative_count: x"), 40L, 256L);
        assertThat(UsageCosts.cost(PRICES, M, tokensOnly, null)).as("the review's $0.516").isEqualByComparingTo("0.516");
    }

    @Test
    void anUntrustedBookingSettlesAtTheReservedMoney() {
        assertThat(UsageCosts.cost(PRICES, M, reviewExample(), null)).isEqualByComparingTo(RESERVED);
    }

    @Test
    void aKnownCacheWritePremiumAboveTheFloorIsKept() {
        Usage premium = NativeUsageCapture.floorToAdmitted(
                new Usage(205, 0, 205, 5, 0, 200).unverifiedBecause("negative_count: x"), 40L, 256L, RESERVED);
        // 5 x 1.0 + 200 x 1.25 + 256 x 2.0 = 767 / 1000
        assertThat(UsageCosts.cost(PRICES, M, premium, null)).isEqualByComparingTo("0.767");
    }

    @Test
    void aTrustedUsageIsPricedExactlyWithItsDiscountOrItsOverrun() {
        assertThat(NativeUsageCapture.floorToAdmitted(new Usage(42, 5, 47, 2, 40, 0), 40L, 256L, RESERVED).bookingFloorUsd())
                .as("a trusted usage carries no floor").isNull();
        assertThat(UsageCosts.cost(PRICES, M, new Usage(42, 5, 47, 2, 40, 0), null)).isEqualByComparingTo("0.016");
        assertThat(UsageCosts.cost(PRICES, M, new Usage(3000, 100, 3100), null)).isEqualByComparingTo("3.2");
    }

    @Test
    void theFloorIsNeverSerialized() throws Exception {
        ObjectMapper json = new ObjectMapper();
        String wire = json.writeValueAsString(reviewExample());
        assertThat(wire).doesNotContain("booking").doesNotContain("0.552");
        Usage back = json.readValue(wire, Usage.class);
        assertThat(back.bookingFloorUsd()).isNull();
        assertThat(back.unverified()).isEqualTo(reviewExample().unverified());
        ChatCompletionResponse r = new ChatCompletionResponse("id", "chat.completion", 0L, M,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")), reviewExample());
        assertThat(json.writeValueAsString(r)).doesNotContain("0.552");
    }

    @Test
    void anIdentityUnverifiedAnswerIsNotCacheableAndAUsageUnverifiedOneStillIs() {
        ChatCompletionResponse usageOnly = new ChatCompletionResponse("id", "chat.completion", 0L, M,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")), reviewExample());
        assertThat(dev.pointsman.gateway.cache.CacheServiceAccess.cacheable(usageOnly)).isTrue();
        ChatCompletionResponse identity = usageOnly.withUsage(new Usage(40, 8, 48)
                .unverifiedBecause("native_model_mismatch: reported=other"));
        assertThat(dev.pointsman.gateway.cache.CacheServiceAccess.cacheable(identity)).isFalse();
    }
}
