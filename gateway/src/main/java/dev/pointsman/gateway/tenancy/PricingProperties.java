package dev.pointsman.gateway.tenancy;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * Per-model token pricing, used to turn a request's token usage into a USD cost for
 * {@link UsageEvent} records and budget enforcement.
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
 * <p>Prices are USD per 1,000 tokens. A model with no configured rate costs {@code 0} — usage is
 * still recorded (token counts), it simply does not draw down a budget. Operators are expected to
 * keep these current; the shipped defaults are illustrative starting points.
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
