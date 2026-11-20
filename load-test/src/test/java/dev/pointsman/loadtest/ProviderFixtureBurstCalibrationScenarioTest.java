package dev.pointsman.loadtest;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderFixtureBurstCalibrationScenarioTest {
    @Test
    void onlyACompleteAll200BurstPassesFixtureCalibration() {
        assertThat(ProviderFixtureBurstCalibrationScenario.allSuccessful(1280, 1280, 1280, 0)).isTrue();
        assertThat(ProviderFixtureBurstCalibrationScenario.allSuccessful(1280, 1279, 1279, 1)).isFalse();
        assertThat(ProviderFixtureBurstCalibrationScenario.allSuccessful(1280, 1280, 1279, 1)).isFalse();
        assertThat(ProviderFixtureBurstCalibrationScenario.allSuccessful(0, 0, 0, 0)).isFalse();
    }
}
