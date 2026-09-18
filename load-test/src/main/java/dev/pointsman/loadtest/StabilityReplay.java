package dev.pointsman.loadtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The stability gate applied to a RETAINED resource series, for judging earlier evidence under corrected rules
 * without rerunning the load. Prints the thresholds in force and the verdict; exit 0 = passes, 3 = fails. The
 * output belongs beside the evidence as a separately dated retrospective, never in place of the run's own verdict.
 *
 * <p>Usage: {@code StabilityReplay <prom-series.csv> <window start epoch ms>}
 */
public final class StabilityReplay {

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("usage: StabilityReplay <prom-series.csv> <window start epoch ms>");
            System.exit(64);
        }
        List<String> series = Files.readAllLines(Path.of(args[0]));
        long windowStart = Long.parseLong(args[1]);
        String problem = SoakScenario.stabilityFailure(series, windowStart);
        System.out.println("series: " + args[0] + " (" + (series.size() - 1) + " samples); window start " + windowStart);
        System.out.println("thresholds: " + SoakScenario.thresholdsSummary());
        System.out.println(problem == null ? "STABILITY PASS under these rules" : "STABILITY FAIL: " + problem);
        System.exit(problem == null ? 0 : 3);
    }

    private StabilityReplay() {
    }
}
