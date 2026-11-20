package dev.pointsman.gateway.tenancy;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * Per-model token pricing as SEED DATA for the models table: {@code RegistrySeed} copies these
 * rates into each seeded model row, and at runtime every cost - {@link UsageEvent} records,
 * budgets, the cost strategy, the reward - is priced by {@code RegistrySnapshot.cost} from the
 * models-table rates, never from this object. Nothing calls {@link #cost} at runtime; edit a
 * model's rate through the registry, not here.
 *
 * <pre>
 * pointsman:
 *   pricing:
 *     models:
 *       gpt-4o-mini:
 *         input-per-1k:  0.00015
 *         output-per-1k: 0.0006
 * </pre>
 *
 * <p>Prices are USD per 1,000 tokens. A model seeded with no rate carries null rates in its row
 * and costs {@code 0} - usage is still recorded (token counts), it simply does not draw down a
 * budget. The shipped defaults are illustrative starting points for the seed.
 */
@ConfigurationProperties(prefix = "pointsman.pricing")
public record PricingProperties(Map<String, ModelRate> models) {

    public PricingProperties {
        models = models == null ? Map.of() : models;
    }

    /** USD per 1,000 input / output tokens for one model. */
    public record ModelRate(BigDecimal inputPer1k, BigDecimal outputPer1k) {
    }

    /** Cost in USD for a call; {@code 0} (not an error) when the model has no configured rate. */
    public BigDecimal cost(String model, int promptTokens, int completionTokens) {
        ModelRate rate = models.get(model);
        if (rate == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal input = nz(rate.inputPer1k()).multiply(BigDecimal.valueOf(promptTokens));
        BigDecimal output = nz(rate.outputPer1k()).multiply(BigDecimal.valueOf(completionTokens));
        return input.add(output).divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
