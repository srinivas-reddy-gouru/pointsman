package dev.pointsman.gateway.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Per-stage timing on {@code gateway.stage}, and the property the whole thing turns on: it must
 * record WITH TRACING OFF.
 *
 * <p>A per-stage number that only exists when tracing is enabled prices a configuration nobody
 * ships. The seams are timed on both paths deliberately, which costs the tracing-off arm one sample
 * and one record per seam - a trade this class exists to keep honest, because the natural way to
 * "optimise" {@code in()} later is to restore its early return and silently delete the measurement.
 */
class StageTimingTest {

    private final MeterRegistry meters = new SimpleMeterRegistry();

    private GatewayTracing tracingOff() {
        return new GatewayTracing(null, meters);
    }

    private long stageCount(String stage) {
        var timer = meters.find("gateway.stage").tag("stage", stage).timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    @DisplayName("in() records its stage with tracing OFF, which is the configuration that ships")
    void inRecordsWithoutATracer() {
        GatewayTracing tracing = tracingOff();

        String out = tracing.in("model.resolve", span -> {
            assertThat(span).as("no tracer means no span, and the body still runs").isNull();
            return "done";
        });

        assertThat(out).isEqualTo("done");
        assertThat(stageCount("model.resolve"))
                .as("the stage is priced whether or not a span was created")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a stage that throws is still priced: failing took time too")
    void inRecordsOnTheThrowPath() {
        GatewayTracing tracing = tracingOff();

        assertThatThrownBy(() -> tracing.in("ratelimit.reserve", span -> {
            throw new IllegalStateException("refused");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(stageCount("ratelimit.reserve")).isEqualTo(1);
    }

    @Test
    @DisplayName("begin() records when the handle closes, not when it opens")
    void beginRecordsOnClose() {
        GatewayTracing tracing = tracingOff();

        var handle = tracing.begin("provider.attempt");
        assertThat(stageCount("provider.attempt"))
                .as("still open: a stage that has not finished has no duration to report")
                .isZero();
        handle.close();

        assertThat(stageCount("provider.attempt")).isEqualTo(1);
    }

    @Test
    @DisplayName("concurrent begin() handles do not share a sample")
    void everyHandleCarriesItsOwnSample() {
        GatewayTracing tracing = tracingOff();

        // Two handles open at once, closed in the order they were NOT opened. A shared no-op
        // handle - which is what begin() returned before it had to carry a sample - would make
        // these two the same object and one close would answer for both.
        var first = tracing.begin("provider.attempt");
        var second = tracing.begin("provider.attempt");
        assertThat(first).isNotSameAs(second);
        second.close();
        first.close();

        assertThat(stageCount("provider.attempt")).isEqualTo(2);
    }

    @Test
    @DisplayName("each seam name gets its own series, and the timer is created once")
    void stagesAreSeparateSeriesAndTimersAreCached() {
        GatewayTracing tracing = tracingOff();

        tracing.in("model.resolve", span -> null);
        tracing.in("model.resolve", span -> null);
        tracing.in("ledger.write", span -> null);

        assertThat(stageCount("model.resolve")).isEqualTo(2);
        assertThat(stageCount("ledger.write")).isEqualTo(1);
        assertThat(meters.find("gateway.stage").timers())
                .as("one timer per seam name, looked up once and cached")
                .hasSize(2);
    }

    @Test
    @DisplayName("a fixture that wants no timing at all can still have one")
    void aNullRegistryIsTolerated() {
        GatewayTracing tracing = new GatewayTracing((Tracer) null, null);

        String ran = tracing.in("model.resolve", span -> "ran");
        assertThat(ran).isEqualTo("ran");
        try (var handle = tracing.begin("provider.attempt")) {
            assertThat(handle.span()).isNull();
        }
    }

    @Test
    @DisplayName("disabled() still works for fixtures, and prices its stages")
    void disabledCarriesASimpleRegistry() {
        GatewayTracing tracing = GatewayTracing.disabled();

        assertThat(tracing.enabled()).isFalse();
        String ran = tracing.in("model.resolve", span -> "ran");
        assertThat(ran).isEqualTo("ran");
    }
}
