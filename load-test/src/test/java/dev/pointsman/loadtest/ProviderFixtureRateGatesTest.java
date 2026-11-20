package dev.pointsman.loadtest;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The direct fixture test passes only when the fixture sustained the rate, not merely when some requests succeeded. */
class ProviderFixtureRateGatesTest {

    @Test
    void aFixtureThatSustainsTheRateWithinTheLatencyBandPasses() {
        assertThat(ProviderFixtureRateScenario.fixtureFailure(36_000, 35_990, 35_990, 35_990, 35_990, 255, 640)).isNull();
    }

    @Test
    void droppedOrUnfinishedLoadFails() {
        assertThat(ProviderFixtureRateScenario.fixtureFailure(36_000, 20_000, 20_000, 20_000, 20_000, 255, 640))
                .contains("insufficient load");
        assertThat(ProviderFixtureRateScenario.fixtureFailure(36_000, 35_990, 35_000, 35_000, 35_000, 255, 640))
                .contains("started");
        assertThat(ProviderFixtureRateScenario.fixtureFailure(36_000, 35_990, 35_990, 35_000, 35_000, 255, 640))
                .contains("completed");
    }

    @Test
    void errorsOrASlowFixtureFail() {
        assertThat(ProviderFixtureRateScenario.fixtureFailure(36_000, 35_990, 35_990, 35_990, 35_900, 255, 640))
                .contains("answered 200");
        assertThat(ProviderFixtureRateScenario.fixtureFailure(36_000, 35_990, 35_990, 35_990, 35_990, 1_750, 2_400))
                .as("the smoke's gateway-observed latency would fail the fixture's own gate").contains("median");
        assertThat(ProviderFixtureRateScenario.fixtureFailure(36_000, 35_990, 35_990, 35_990, 35_990, 260, 1_500))
                .contains("p99");
    }
}
