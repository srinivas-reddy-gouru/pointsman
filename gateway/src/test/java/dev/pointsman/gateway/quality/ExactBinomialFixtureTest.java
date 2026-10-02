package dev.pointsman.gateway.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.quality.adjudication.ExactBinomial;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;

/**
 * AQ18: the exact bounds match an INDEPENDENT implementation. {@code exact_binomial_fixture.json} was produced by
 * SciPy ({@code binomtest(...).proportion_ci(method="exact")}); the Java side is Commons Math's Beta quantile. Two
 * implementations agreeing to 1e-9 on 395 cases - including x = 0, x = n, n = 1 and Bonferroni-sized alphas - is
 * the arithmetic check, not a copy of the formula.
 */
class ExactBinomialFixtureTest {

    @Test
    void everyFixtureCaseMatchesTheIndependentImplementation() throws Exception {
        JsonNode fixture = new ObjectMapper().readTree(getClass().getResourceAsStream("/quality/exact_binomial_fixture.json"));
        JsonNode cases = fixture.get("cases");
        assertThat(cases.size()).isGreaterThan(300);
        for (JsonNode c : cases) {
            ExactBinomial.Interval i = ExactBinomial.twoSided(c.get("successes").asLong(), c.get("trials").asLong(),
                    c.get("alpha").asDouble());
            assertThat(i.lower()).as("lower %s", c).isCloseTo(c.get("lower").asDouble(), offset(1e-9));
            assertThat(i.upper()).as("upper %s", c).isCloseTo(c.get("upper").asDouble(), offset(1e-9));
        }
    }

    @Test
    void knownAnswersAndEdges() {
        // 59 successes of 59 clears 0.95 only one-sided at 95 %: two-sided at alpha 0.10 has lower = 0.05^(1/59).
        ExactBinomial.Interval all59 = ExactBinomial.twoSided(59, 59, 0.10);
        assertThat(all59.lower()).isCloseTo(Math.pow(0.05, 1.0 / 59), offset(1e-12));
        assertThat(all59.lower()).isGreaterThan(0.95);
        assertThat(ExactBinomial.twoSided(58, 58, 0.10).lower()).isLessThan(0.95);
        assertThat(ExactBinomial.twoSided(0, 10, 0.05).lower()).isZero();
        assertThat(ExactBinomial.twoSided(10, 10, 0.05).upper()).isEqualTo(1.0);
    }

    @Test
    void emptyEvidenceHasNoInterval() {
        assertThatThrownBy(() -> ExactBinomial.twoSided(0, 0, 0.05)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExactBinomial.twoSided(-1, 5, 0.05)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExactBinomial.twoSided(6, 5, 0.05)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExactBinomial.twoSided(1, 5, Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExactBinomial.twoSided(1, 5, 1.0)).isInstanceOf(IllegalArgumentException.class);
    }
}
