package dev.pointsman.gateway.observability;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Batch 55, Phase D: the cgroup v2 memory reader over a fixture directory shaped like /sys/fs/cgroup. */
class CgroupMemoryMetricsTest {

    @TempDir Path dir;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicLong now = new AtomicLong(1_000_000);

    private void cgroup(String current, String max, String stat) throws IOException {
        if (current != null) Files.writeString(dir.resolve("memory.current"), current);
        if (max != null) Files.writeString(dir.resolve("memory.max"), max);
        if (stat != null) Files.writeString(dir.resolve("memory.stat"), stat);
    }

    private CgroupMemoryMetrics metrics() {
        return new CgroupMemoryMetrics(meters, true, dir, 5000, now::get);
    }

    private double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    @Test
    void theWorkingSetIsCurrentMinusInactiveFileAgainstTheLimit() throws IOException {
        cgroup("2000000000\n", "2684354560\n", "anon 1400000000\nfile 600000000\ninactive_file 450000000\nactive_file 150000000\n");
        metrics();
        assertThat(gauge("gateway.cgroup.memory.working_set")).isEqualTo(1_550_000_000d);
        assertThat(gauge("gateway.cgroup.memory.limit")).isEqualTo(2_684_354_560d);
        assertThat(gauge("gateway.cgroup.memory.limit_set")).isEqualTo(1d);
        assertThat(gauge("gateway.cgroup.memory.readable")).isEqualTo(1d);
    }

    @Test
    void anUnlimitedContainerHasNoLimitAndSaysSoNeverZero() throws IOException {
        cgroup("500\n", "max\n", "inactive_file 100\n");
        metrics();
        assertThat(gauge("gateway.cgroup.memory.limit")).isNaN();
        assertThat(gauge("gateway.cgroup.memory.limit_set")).isZero();
        assertThat(gauge("gateway.cgroup.memory.readable")).isEqualTo(1d);
    }

    @Test
    void missingFilesAreUnreadableNaNNeverZero() {
        metrics();
        assertThat(gauge("gateway.cgroup.memory.working_set")).isNaN();
        assertThat(gauge("gateway.cgroup.memory.limit")).isNaN();
        assertThat(gauge("gateway.cgroup.memory.readable")).isZero();
        assertThat(gauge("gateway.cgroup.memory.limit_set")).isZero();
    }

    @Test
    void aStatWithoutInactiveFileIsUnreadableNotAZeroCache() throws IOException {
        cgroup("500\n", "1000\n", "anon 400\nfile 100\n");
        metrics();
        assertThat(gauge("gateway.cgroup.memory.working_set")).isNaN();
        assertThat(gauge("gateway.cgroup.memory.readable")).isZero();
    }

    @Test
    void garbageAndOversizedFilesAreUnreadable() throws IOException {
        cgroup("not-a-number\n", "1000\n", "inactive_file 1\n");
        metrics();
        assertThat(gauge("gateway.cgroup.memory.readable")).isZero();
        Files.writeString(dir.resolve("memory.current"), "1".repeat(CgroupMemoryMetrics.MAX_FILE_BYTES + 10));
        now.addAndGet(10_000);
        assertThat(gauge("gateway.cgroup.memory.readable")).isZero();
    }

    @Test
    void readsAreBoundedToOncePerIntervalWhateverTheScrapeRate() throws IOException {
        cgroup("500\n", "1000\n", "inactive_file 100\n");
        metrics();
        assertThat(gauge("gateway.cgroup.memory.working_set")).isEqualTo(400d);
        Files.writeString(dir.resolve("memory.current"), "900\n");
        assertThat(gauge("gateway.cgroup.memory.working_set")).as("within the interval: the cached reading").isEqualTo(400d);
        now.addAndGet(5_000);
        assertThat(gauge("gateway.cgroup.memory.working_set")).as("after it: re-read").isEqualTo(800d);
    }

    @Test
    void disabledRegistersNothingSoTheUnobservableAlertSeesNoSeries() {
        new CgroupMemoryMetrics(meters, false, dir, 5000, now::get);
        assertThat(meters.find("gateway.cgroup.memory.readable").gauge()).isNull();
    }
}
