package dev.pointsman.gateway.tenancy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link PricingProperties#cost}. */
class PricingPropertiesTest {

    private final PricingProperties pricing = new PricingProperties(Map.of(
            "gpt-4o-mini", new PricingProperties.ModelRate(
                    new BigDecimal("0.00015"), new BigDecimal("0.0006"))));

    @Test
    void computesCostFromInputAndOutputRates() {
        // (0.00015 * 1000 + 0.0006 * 500) / 1000 = (0.15 + 0.30) / 1000 = 0.00045
        assertThat(pricing.cost("gpt-4o-mini", 1000, 500)).isEqualByComparingTo("0.00045");
    }

    @Test
    void unknownModelCostsZero() {
        assertThat(pricing.cost("some-unpriced-model", 1000, 1000)).isEqualByComparingTo("0");
    }

    @Test
    void nullModelsMapDefaultsToEmpty() {
        assertThat(new PricingProperties(null).cost("gpt-4o-mini", 10, 10)).isEqualByComparingTo("0");
    }
}
