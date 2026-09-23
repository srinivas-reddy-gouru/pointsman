package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

class WorkloadTimingTest {
    @TempDir Path dir;
    final AtomicLong nano = new AtomicLong();
    final AtomicLong wall = new AtomicLong(1_000_000);
    WorkloadTiming create() throws Exception {
        return new WorkloadTiming(dir.resolve("timing.json"), "test-run", 1000, "policy", wall::get, nano::get);
    }
    void advance(long ms) { nano.set(ms*1_000_000);wall.set(1_000_000+ms); }

    @Test void plannedIntervalExistsBeforeAnyTickAndIsNotSuccessful() throws Exception {
        create();var node=new ObjectMapper().readTree(dir.resolve("timing.json").toFile());
        assertThat(node.path("state").asText()).isEqualTo("STARTED");
        assertThat(node.path("planned_end_wall_ms").asLong()).isEqualTo(1_001_000);
        assertThat(node.path("pass").asBoolean()).isFalse();
    }
    @Test void exactEndAndLateTicksAreNotAdmitted() throws Exception {
        var t=create();advance(999);assertThat(t.tick()).isNotNull();
        advance(1000);assertThat(t.tick()).isNull();advance(1100);assertThat(t.tick()).isNull();
    }
    @Test void admittedTickKeepsLateStartVisible() throws Exception {
        var t=create();advance(999);var tick=t.tick();advance(1005);
        assertThat(t.columns(tick,nano.get())).isEqualTo(",1000999,999000000,1005000000");
    }
    @Test void earlyTickerStopIsRefused() throws Exception {
        var t=create();advance(999);
        assertThatThrownBy(()->t.tickerStopped(1)).isInstanceOf(IllegalStateException.class);
    }
    @Test void queuedClientIsNotMistakenForDrainedInFlightZero() throws Exception {
        var t=create();advance(1000);t.tickerStopped(2);
        assertThatThrownBy(()->t.clientsDrained(1,1,0)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->t.clientsDrained(2,1,1)).isInstanceOf(IllegalStateException.class);
    }
    @Test void finishRequiresClientDrain() throws Exception {
        var t=create();Path csv=dir.resolve("out.csv");Files.writeString(csv,"retained\n");
        assertThatThrownBy(()->t.finish(true,null,csv)).isInstanceOf(IllegalStateException.class);
    }
    @Test void successfulSealNamesExactCsvAndCheckpoints() throws Exception {
        var t=create();advance(1000);t.tickerStopped(1);advance(1020);t.clientsDrained(1,1,0);
        Path csv=dir.resolve("out.csv");Files.writeString(csv,"retained\n");advance(1100);
        assertThat(t.finish(true,null,csv)).isTrue();
        var node=new ObjectMapper().readTree(dir.resolve("timing.json").toFile());
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(csv)));
        assertThat(node.path("client_outcomes_sha256").asText()).isEqualTo(hash);
        assertThat(node.path("completed").asLong()).isEqualTo(1);
        assertThat(node.path("sealed").path("elapsed_ns").asLong()).isEqualTo(1_100_000_000);
        assertThatThrownBy(()->t.finish(true,null,csv)).isInstanceOf(IllegalStateException.class);
    }
    @Test void ledgerOrWriterFailureCannotSealSuccess() throws Exception {
        var t=create();advance(1000);t.tickerStopped(1);t.clientsDrained(1,1,0);
        Path csv=dir.resolve("out.csv");Files.writeString(csv,"retained\n");
        assertThat(t.finish(false,"writer failure",csv)).isFalse();
        assertThat(new ObjectMapper().readTree(dir.resolve("timing.json").toFile()).path("pass").asBoolean()).isFalse();
    }
    @Test void existingReceiptCannotBeReused() throws Exception {
        create();assertThatThrownBy(this::create).isInstanceOf(java.io.IOException.class);
    }
    @Test void reversedClockAndMissingTickCannotProduceMeasuredColumns() throws Exception {
        var t=create();nano.set(-1);
        assertThatThrownBy(t::tick).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->t.columns(null,0)).isInstanceOf(IllegalArgumentException.class);
    }
}
