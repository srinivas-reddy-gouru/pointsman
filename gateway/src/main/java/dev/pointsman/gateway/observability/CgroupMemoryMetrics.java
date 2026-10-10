package dev.pointsman.gateway.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongSupplier;

/**
 * THE CONTAINER'S MEMORY, AS THE KERNEL ACCOUNTS IT (batch 55, Phase D; Q10.14 memory pressure; wording corrected by
 * review 56 F4).
 *
 * <p>The JVM heap is not the question: the heap is a quarter of the container limit and misses direct buffers, native
 * memory and kernel memory. This reads the gateway's own cgroup v2 files - read-only, small, at most once per
 * {@code min-interval-ms} however often the registry is scraped - and exports:
 * <ul>
 *   <li>{@code gateway.cgroup.memory.working_set} (bytes): {@code memory.current - inactive_file}, the WORKING-SET
 *       ESTIMATE cAdvisor and the kubelet report. It is NOT the unreclaimable footprint: it still contains active file
 *       cache and reclaimable kernel memory ({@code slab_reclaimable}, e.g. the dentry cache this gateway has grown
 *       before), which the kernel can drop under pressure. By construction it is at least anon + shmem + every kind of
 *       kernel memory, so it reads AT OR ABOVE the v1 resource policy's footprint (anonymous + shared + unreclaimable
 *       kernel memory, docs/how-to/deploy.md) - an early warning, never a later one, and not proof of an imminent OOM;</li>
 *   <li>{@code gateway.cgroup.memory.limit} (bytes): {@code memory.max};</li>
 *   <li>{@code gateway.cgroup.memory.limit_set}: 1 when a numeric limit is set, 0 when it is {@code max} or unreadable;</li>
 *   <li>{@code gateway.cgroup.memory.readable}: 1 when the files were read, 0 when they were not.</li>
 * </ul>
 * MISSING DATA IS NEVER ZERO: an unreadable working set or limit is NaN (Prometheus exports NaN, and a comparison with NaN
 * is false), and the 0/1 gauges let an alert fire on the missing data itself (GatewayMemoryUnobservable). A cgroup v1
 * host, a gateway outside a container, or a container without a memory limit is unobservable here, by name, not healthy.
 *
 * <p>Alert rules: GatewayMemoryPressure and GatewayMemoryUnobservable in docker/grafana/alert-rules.yml, rendered from
 * docker/grafana/alert-policy.env (threshold 0.80, for 5m). The 0.80 is an OPERATIONAL warning level that reuses the
 * policy's percentage because the working set is a superset of the policy footprint; it does not implement, measure
 * or replace the frozen qualification resource policy, which keeps its own formula.
 */
@Component
public class CgroupMemoryMetrics {

    private static final Logger log = LoggerFactory.getLogger(CgroupMemoryMetrics.class);
    /** A cgroup interface file is a few hundred bytes; anything longer is not what we expect and is not parsed. */
    static final int MAX_FILE_BYTES = 64 * 1024;

    record Reading(double workingSet, double limit, boolean limitSet, boolean readable) {
        static final Reading UNREADABLE = new Reading(Double.NaN, Double.NaN, false, false);
    }

    private final Path root;
    private final long minIntervalMs;
    private final LongSupplier clock;
    private volatile Reading last = Reading.UNREADABLE;
    private volatile long lastReadAt = Long.MIN_VALUE;
    private volatile boolean warned;

    @org.springframework.beans.factory.annotation.Autowired
    public CgroupMemoryMetrics(MeterRegistry meters,
                               @Value("${pointsman.observability.cgroup-memory.enabled:true}") boolean enabled,
                               @Value("${pointsman.observability.cgroup-memory.path:/sys/fs/cgroup}") String path,
                               @Value("${pointsman.observability.cgroup-memory.min-interval-ms:5000}") long minIntervalMs) {
        this(meters, enabled, Path.of(path), minIntervalMs, System::currentTimeMillis);
    }

    CgroupMemoryMetrics(MeterRegistry meters, boolean enabled, Path root, long minIntervalMs, LongSupplier clock) {
        this.root = root;
        this.minIntervalMs = Math.max(0, minIntervalMs);
        this.clock = clock;
        if (!enabled) {
            log.info("cgroup memory metrics are OFF (pointsman.observability.cgroup-memory.enabled=false): the gateway's "
                    + "container memory is not observed here; GatewayMemoryUnobservable fires on the missing series");
            return;
        }
        Gauge.builder("gateway.cgroup.memory.working_set", this, m -> m.reading().workingSet()).baseUnit("bytes")
                .description("cgroup v2 memory.current minus inactive_file: a working-set estimate (still includes active file "
                        + "cache and reclaimable slab); NaN when unreadable")
                .register(meters);
        Gauge.builder("gateway.cgroup.memory.limit", this, m -> m.reading().limit()).baseUnit("bytes")
                .description("cgroup v2 memory.max; NaN when unlimited or unreadable").register(meters);
        Gauge.builder("gateway.cgroup.memory.limit_set", this, m -> m.reading().limitSet() ? 1 : 0)
                .description("1 when the container has a numeric memory limit").register(meters);
        Gauge.builder("gateway.cgroup.memory.readable", this, m -> m.reading().readable() ? 1 : 0)
                .description("1 when the cgroup v2 memory files were read on the last sample").register(meters);
    }

    /** The current reading, refreshed at most once per min-interval. */
    Reading reading() {
        long now = clock.getAsLong();
        if (lastReadAt != Long.MIN_VALUE && now - lastReadAt < minIntervalMs) {
            return last;
        }
        lastReadAt = now;
        Reading r = read();
        if (!r.readable() && !warned) {
            warned = true;
            log.warn("cgroup v2 memory files under {} are not readable: container memory is UNOBSERVED by the gateway "
                    + "(gateway_cgroup_memory_readable 0; GatewayMemoryUnobservable). Not a cgroup v2 container, or a "
                    + "different mount: set pointsman.observability.cgroup-memory.path", root);
        }
        last = r;
        return r;
    }

    Reading read() {
        try {
            long current = Long.parseLong(small(root.resolve("memory.current")).trim());
            long inactiveFile = statField(small(root.resolve("memory.stat")), "inactive_file");
            String max = small(root.resolve("memory.max")).trim();
            boolean limitSet = !"max".equals(max);
            double limit = limitSet ? Long.parseLong(max) : Double.NaN;
            if (current < 0 || inactiveFile < 0 || (limitSet && limit <= 0)) {
                return Reading.UNREADABLE;
            }
            return new Reading(Math.max(0, current - inactiveFile), limit, limitSet, true);
        } catch (IOException | RuntimeException e) {
            return Reading.UNREADABLE;
        }
    }

    private static String small(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] b = in.readNBytes(MAX_FILE_BYTES + 1);
            if (b.length > MAX_FILE_BYTES) {
                throw new IOException(file + " is larger than " + MAX_FILE_BYTES + " bytes");
            }
            return new String(b, StandardCharsets.US_ASCII);
        }
    }

    /** One {@code name value} line of memory.stat; -1 when absent (which makes the reading unreadable, never zero). */
    static long statField(String stat, String name) {
        for (String line : stat.split("\n")) {
            int sp = line.indexOf(' ');
            if (sp > 0 && line.substring(0, sp).equals(name)) {
                return Long.parseLong(line.substring(sp + 1).trim());
            }
        }
        return -1;
    }
}
