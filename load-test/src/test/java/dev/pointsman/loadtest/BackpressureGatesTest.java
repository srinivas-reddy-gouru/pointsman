package dev.pointsman.loadtest;

import org.HdrHistogram.Histogram;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

class BackpressureGatesTest {
    @ParameterizedTest
    @CsvSource({
            "1000,1000,100,900,true,true",
            "1000,1000,100,899,true,false", // A single provider/transport error changes resilience state.
            "1000,1000,100,1,true,false", // Other HTTP failures are not invisible.
            "1000,1000,0,1000,true,false", // Shedding everything protects no admitted work.
            "1000,1000,1000,0,true,false",
            "1000,500,100,400,true,false", // Missing offers cannot disappear from the denominator.
            "1000,1000,100,900,false,false",
            "0,0,0,0,true,false"
    })
    void everyOfferAndBothSuccessfulOutcomesMustBeRepresented(long offered, long observed,
            long admitted, long verifiedShed, boolean drained, boolean expected) {
        assertThat(BackpressureScenario.saneTraffic(offered, observed, admitted, verifiedShed, drained))
                .isEqualTo(expected);
    }

    @Test
    void onlyTheGatewayIntakeEnvelopeWithARetryHintCountsAsShedding() {
        String overloaded = "{\"error\":{\"code\":\"overloaded\"}}";
        assertThat(BackpressureScenario.isIntakeShed(503, "1", overloaded)).isTrue();
        assertThat(BackpressureScenario.isIntakeShed(500, "1", overloaded)).isFalse();
        assertThat(BackpressureScenario.isIntakeShed(503, "1", "{\"error\":{\"code\":\"provider_error\"}}"))
                .isFalse();
        assertThat(BackpressureScenario.isIntakeShed(503, "1", "unavailable")).isFalse();
        for (String hint : new String[]{"", "0", "-1", "invalid"}) {
            assertThat(BackpressureScenario.isIntakeShed(503, hint, overloaded)).isFalse();
        }
    }

    @Test
    void concurrentSamplesRetainTheirPopulation() throws Exception {
        Histogram samples = new Histogram(60_000_000, 3);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var work = new ArrayList<Future<?>>();
            for (int i = 0; i < 40; i++) {
                work.add(workers.submit(() -> {
                    for (int n = 0; n < 1000; n++) BackpressureScenario.recordLatency(samples, 1000);
                }));
            }
            for (var future : work) future.get();
        }
        assertThat(samples.getTotalCount()).isEqualTo(40_000);
        assertThat(samples.getCountAtValue(1000)).isEqualTo(40_000);
    }
}
