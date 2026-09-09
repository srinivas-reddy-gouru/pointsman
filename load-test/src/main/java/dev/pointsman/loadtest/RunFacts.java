package dev.pointsman.loadtest;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * What a benchmark run has to record about ITSELF: which arm, which commit, which machine, which
 * features, and what the gateway JVM cost while it ran.
 *
 * <p>This exists because a number without its conditions is not reusable. Two facts drove it. The
 * result block used to hardcode a flag list that was true on the day it was typed and never checked
 * again, and it hardcoded "Colima" into a host row regardless of the host, so every recorded row
 * claimed a machine it may not have run on. benchmarks.md makes the fingerprint a credibility
 * claim, and a false credibility claim is worse than an absent one.
 *
 * <p>Everything here DEGRADES rather than fails. A benchmark that dies because it could not read
 * /proc has turned a reporting detail into an outage of the measurement.
 */
final class RunFacts {

    /** The arm label, recorded verbatim. Unlabelled runs say so rather than inventing a name. */
    static final String ARM = SoakScenario.env("ARM", "(unlabelled)");

    private RunFacts() { }

    // -- the machine ---------------------------------------------------------

    /**
     * The real host, detected rather than asserted. Linux reads the model name out of
     * /proc/cpuinfo; macOS asks sysctl; anything else says "unknown cpu" instead of guessing.
     */
    static String cpuModel() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("linux")) {
            String fromProc = firstProcValue("/proc/cpuinfo", "model name");
            if (fromProc != null) {
                return fromProc;
            }
        }
        String sysctl = exec("sysctl", "-n", "machdep.cpu.brand_string");
        return sysctl.isBlank() ? "unknown cpu" : sysctl;
    }

    /**
     * Where the load actually ran, as a fact rather than a habit. The old row said "Colima" on
     * every host; this says what it can prove - a Linux container, a Linux host, macOS with a
     * named VM runtime, or plainly that it does not know.
     */
    static String hostKind() {
        String os = System.getProperty("os.name", "unknown");
        String version = System.getProperty("os.version", "");
        if (os.toLowerCase().contains("linux")) {
            String container = Files.exists(Path.of("/.dockerenv")) ? " (in a container)" : " (bare host)";
            return os + " " + version + container;
        }
        if (os.toLowerCase().contains("mac")) {
            // The stub and stores run in a VM on macOS; name the one that is actually running
            // rather than assuming which.
            String runtime = "no docker VM detected";
            if (!exec("sh", "-c", "command -v colima >/dev/null && colima status 2>&1 | grep -qi running && echo yes").isBlank()) {
                runtime = "stores in Colima";
            } else if (!exec("sh", "-c", "docker info --format '{{.Name}}' 2>/dev/null").isBlank()) {
                runtime = "stores in " + exec("sh", "-c", "docker info --format '{{.Name}}' 2>/dev/null");
            }
            return os + " " + version + " (" + runtime + ")";
        }
        return os + " " + version;
    }

    // -- the gateway JVM's cost ----------------------------------------------

    /** Peak RSS of a gateway JVM in MB, or -1 where it cannot be read. */
    static long peakRssMb(long pid) {
        String value = firstProcValue("/proc/" + pid + "/status", "VmHWM");
        if (value != null) {
            // "VmHWM:    123456 kB"
            String digits = value.replaceAll("[^0-9]", "");
            if (!digits.isEmpty()) {
                return Long.parseLong(digits) / 1024;
            }
        }
        String rss = exec("ps", "-o", "rss=", "-p", String.valueOf(pid));   // current, not peak
        return rss.isBlank() ? -1 : Long.parseLong(rss.trim()) / 1024;
    }

    /** CPU seconds consumed by a gateway JVM so far, or -1 where it cannot be read. */
    static double cpuSeconds(long pid) {
        try {
            Path stat = Path.of("/proc/" + pid + "/stat");
            if (Files.exists(stat)) {
                String[] fields = Files.readString(stat).split("\\s+");
                // utime (14) + stime (15), 1-indexed per proc(5), in clock ticks.
                double ticks = Double.parseDouble(fields[13]) + Double.parseDouble(fields[14]);
                return ticks / 100.0;   // USER_HZ is 100 on every Linux this runs on
            }
        } catch (Exception degraded) {
            // fall through to ps
        }
        String out = exec("ps", "-o", "time=", "-p", String.valueOf(pid)).trim();
        if (out.isBlank()) {
            return -1;
        }
        try {
            String[] parts = out.split(":");   // [HH:]MM:SS
            double seconds = 0;
            for (String part : parts) {
                seconds = seconds * 60 + Double.parseDouble(part);
            }
            return seconds;
        } catch (RuntimeException unparsable) {
            return -1;
        }
    }

    /**
     * The JVM's own account of its native memory, from {@code jcmd VM.native_memory summary}.
     *
     * <p>Every benchmark so far reported peak RSS a few hundred MB above the heap and could say
     * nothing about what that was. This replaces the guess with the JVM's own decomposition -
     * heap, metaspace, code cache, thread stacks, GC structures, compiler, internal - so the part
     * that is genuinely unaccounted for is a SUBTRACTION rather than the whole gap.
     *
     * <p>Returns reserved and committed KB per category. COMMITTED is the number that matters
     * against RSS; reserved is address space and is routinely far larger, which is why quoting
     * reserved as "memory used" overstates a JVM's footprint. Empty when the flag is absent (the
     * shipped image does not carry it) or jcmd cannot reach the process, which is a missing fact
     * rather than a failed run.
     */
    static Map<String, Long> nativeMemoryCommittedKb(long pid) {
        return parseNativeMemory(exec("jcmd", String.valueOf(pid), "VM.native_memory", "summary"));
    }

    /**
     * The parse, split from the {@code jcmd} call so it can be checked against a SAVED dump rather
     * than only against whatever JVM happens to be alive. That split is not decoration: the first
     * version of this pattern required the parenthesis to close immediately after {@code committed},
     * and silently dropped every line carrying a third field - which is how "Shared class space"
     * read as absent rather than as 12 MB.
     */
    static Map<String, Long> parseNativeMemory(String out) {
        Map<String, Long> byCategory = new LinkedHashMap<>();
        if (out.isBlank() || !out.contains("Total:")) {
            return byCategory;
        }
        // Lines look like: "-                 Java Heap (reserved=524288KB, committed=524288KB)"
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("-\\s*([A-Za-z ]+?)\\s*\\(reserved=(\\d+)KB, committed=(\\d+)KB[^)]*\\)")
                .matcher(out);
        while (m.find()) {
            byCategory.merge(m.group(1).trim(), Long.parseLong(m.group(3)), Long::sum);
        }
        java.util.regex.Matcher total = java.util.regex.Pattern
                .compile("Total: reserved=(\\d+)KB, committed=(\\d+)KB").matcher(out);
        if (total.find()) {
            byCategory.put("Total", Long.parseLong(total.group(2)));
        }
        return byCategory;
    }

    /** The categories worth a column, in the order an operator reads them. */
    static final List<String> NMT_CATEGORIES = List.of(
            "Java Heap", "Metaspace", "Class", "Thread", "Code", "GC", "Symbol",
            "Shared class space", "Compiler", "Internal", "Other", "Total");

    /** "Java Heap=524288 Class=61440 ..." for one CSV cell; empty when tracking is off. */
    static String nativeMemorySummary(Map<String, Long> committedKb) {
        if (committedKb.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String category : NMT_CATEGORIES) {
            Long kb = committedKb.get(category);
            if (kb != null) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(category.replace(' ', '_')).append('=').append(kb);
            }
        }
        return sb.toString();
    }

    /**
     * RSS minus everything the JVM accounts for, in MB, or -1 when either side is unknown.
     *
     * <p>THIS IS THE POINT OF THE EXERCISE. What is left after the JVM's own categories is the
     * part no Java flag explains: the ONNX runtime's arena when the MiniLM embedder is loaded,
     * direct byte buffers, the allocator's own retained pages, and mapped files. Naming it as a
     * residual keeps it honest - it is what we have not explained, not a thing we have measured.
     */
    static long unaccountedMb(long peakRssMb, Map<String, Long> committedKb) {
        Long totalKb = committedKb.get("Total");
        if (peakRssMb < 0 || totalKb == null) {
            return -1;
        }
        return peakRssMb - (totalKb / 1024);
    }

    /**
     * The residual as a CELL, with its reason when there is not one.
     *
     * <p>The subtraction only means something where the RSS side is a true PEAK and where committed
     * pages are actually resident. On Linux both hold: VmHWM is the high-water mark. On macOS
     * NEITHER does - there is no VmHWM, so {@link #peakRssMb} falls back to {@code ps rss}, which is
     * CURRENT resident size, and the JVM's committed total routinely exceeds what the OS keeps
     * resident. Measured on this host: 410 MB resident against 849 MB committed, a residual of
     * MINUS 439.
     *
     * <p>That negative used to render as an empty cell, which reads as "tracking was off" - the
     * opposite of the truth, since tracking worked and it was the RSS side that could not support
     * the subtraction. It now says so.
     */
    static String unaccountedCell(long peakRssMb, Map<String, Long> committedKb) {
        Long totalKb = committedKb.get("Total");
        if (totalKb == null) {
            return "not tracked (NativeMemoryTracking off)";
        }
        if (peakRssMb < 0) {
            return "unknown (no RSS reading on this host)";
        }
        long residual = peakRssMb - (totalKb / 1024);
        if (residual < 0) {
            return "n/a: RSS " + peakRssMb + " MB is BELOW the JVM's committed " + (totalKb / 1024)
                    + " MB, so there is nothing to attribute. This host reports current RSS rather"
                    + " than a peak, and does not hold committed pages resident.";
        }
        return residual + " MB";
    }

    /** The gateway PIDs the launcher recorded, or empty when the file is absent. */
    static long[] gatewayPids() {
        try {
            Path pids = Path.of(SoakScenario.env("GATEWAY_PIDS_FILE", ".gateway-pids"));
            if (!Files.exists(pids)) {
                return new long[0];
            }
            return Files.readAllLines(pids).stream()
                    .map(String::trim).filter(s -> s.matches("[0-9]+"))
                    .mapToLong(Long::parseLong).toArray();
        } catch (IOException degraded) {
            return new long[0];
        }
    }

    // -- the stage histogram, per leg ----------------------------------------

    /**
     * {@code gateway_stage_seconds} counts per stage, read off the Prometheus scrape.
     *
     * <p>Read at the START and END of a leg and subtracted, because the counters are CUMULATIVE
     * across legs and across runs against a long-lived gateway: a raw read at the end of the hit
     * leg carries the miss leg's stages and yesterday's too, so the per-stage table it feeds would
     * be describing traffic the row does not name.
     */
    static Map<String, Double> stageCounts(String gatewayBase) {
        Map<String, Double> byStage = new LinkedHashMap<>();
        try {
            HttpResponse<String> res = SoakScenario.HTTP.send(
                    HttpRequest.newBuilder(URI.create(gatewayBase + "/actuator/prometheus"))
                            .timeout(java.time.Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                return byStage;
            }
            try (Stream<String> lines = res.body().lines()) {
                lines.filter(l -> l.startsWith("gateway_stage_seconds_count{"))
                        .forEach(l -> {
                            int tag = l.indexOf("stage=\"");
                            int space = l.lastIndexOf(' ');
                            if (tag < 0 || space < 0) {
                                return;
                            }
                            String stage = l.substring(tag + 7, l.indexOf('"', tag + 7));
                            try {
                                byStage.put(stage, Double.parseDouble(l.substring(space + 1)));
                            } catch (NumberFormatException skip) {
                                // a malformed sample is not worth failing a benchmark over
                            }
                        });
            }
        } catch (Exception degraded) {
            // No scrape (actuator off, gateway gone): an empty map, and the CSV column says so.
        }
        return byStage;
    }

    /** end - start per stage, dropping stages that did not move. */
    static Map<String, Double> stageDelta(Map<String, Double> before, Map<String, Double> after) {
        Map<String, Double> delta = new LinkedHashMap<>();
        after.forEach((stage, end) -> {
            double moved = end - before.getOrDefault(stage, 0.0);
            if (moved > 0) {
                delta.put(stage, moved);
            }
        });
        return delta;
    }

    // -- small helpers -------------------------------------------------------

    private static String firstProcValue(String file, String key) {
        try {
            Path path = Path.of(file);
            if (!Files.exists(path)) {
                return null;
            }
            for (String line : Files.readAllLines(path)) {
                if (line.startsWith(key)) {
                    int colon = line.indexOf(':');
                    return colon < 0 ? line : line.substring(colon + 1).trim();
                }
            }
        } catch (IOException | RuntimeException degraded) {
            return null;
        }
        return null;
    }

    static String exec(String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(false).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            p.waitFor();
            return out;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();   // restore the flag; never swallow it
            return "";
        } catch (Exception degraded) {
            return "";   // a missing binary is a missing fact, not a failed benchmark
        }
    }

    static String gitSha() {
        String sha = exec("git", "rev-parse", "--short", "HEAD");
        return sha.isBlank() ? "unknown" : sha;
    }
}
