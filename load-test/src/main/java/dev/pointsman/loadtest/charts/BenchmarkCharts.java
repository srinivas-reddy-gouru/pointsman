package dev.pointsman.loadtest.charts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Five SVG charts from {@code docs/benchmarks-data/*.csv}, written directly, no plotting library.
 *
 * <p>Every plotted value is read from a CSV row at run time and named in a comment at the top of
 * the SVG it lands in, so a reader can check any bar against the data. Nothing here is typed in.
 * Regenerate rather than hand-edit:
 *
 * <pre>
 *   cd load-test && mvn -q -o compile exec:java -Dexec.mainClass=dev.pointsman.loadtest.charts.BenchmarkCharts
 * </pre>
 *
 * <p>The frame is the same on all five: the title is the finding (computed from the same rows as
 * the bars, so it cannot drift from them), the axis description is a muted subtitle, the chart
 * carries its own labels rather than a legend, the category key sits in the footer beside a
 * provenance line. Words are set in the system sans-serif, numbers in a monospace with tabular
 * figures. No box, no axis line: light gridlines only.
 *
 * <p>Colour is by CATEGORY, not by sequence: slate for what cannot be disabled (rate limits,
 * budgets, the reservation, resolution, the provider hop), indigo for optional features (auth, the
 * guardrail chain), amber for the dominant cost (the semantic cache, which on a miss is an
 * embedding). Cycling colours per bar looks prettier and reads worse.
 *
 * <p>Dark mode comes from CSS variables inside each SVG and a {@code prefers-color-scheme} media
 * query, so one file renders correctly in both themes wherever the SVG is shown as an image.
 * The {@code viewBox} has no fixed width, so the chart scales to its container.
 */
public final class BenchmarkCharts {

    // The three categories, and nothing else. The values live in the SVG's own stylesheet.
    static final String CANNOT_DISABLE = "base";
    static final String OPTIONAL = "opt";
    static final String DOMINANT = "dom";

    static final int W = 960, H = 540;
    static final int FOOTER_KEY_Y = 500, FOOTER_SOURCE_Y = 524;

    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "../docs/benchmarks-data");
        Path out = Path.of(args.length > 1 ? args[1] : "../docs/benchmarks-data/charts");
        Files.createDirectories(out);
        List<Map<String, String>> overhead = Csv.read(data.resolve("overhead.csv"));
        List<Map<String, String>> sessions = Csv.read(data.resolve("session-overhead.csv"));
        List<Map<String, String>> throughput = Csv.read(data.resolve("throughput.csv"));

        write(out.resolve("01-feature-cost-waterfall.svg"), waterfall(overhead));
        write(out.resolve("02-hit-vs-miss.svg"), hitVsMiss(overhead));
        write(out.resolve("03-throughput-ceiling.svg"), throughputCeiling(throughput));
        write(out.resolve("04-sessions.svg"), sessions(sessions));
        write(out.resolve("05-per-stage.svg"), perStage(overhead));
        System.out.println("wrote 5 charts to " + out.toAbsolutePath().normalize());
    }

    // ------------------------------------------------------------------ 1. the waterfall

    static String waterfall(List<Map<String, String>> rows) {
        String[] rungs = {"1-baseline (limits active, no auth/guardrails/cache)", "2-auth", "3-guardrails", "4-cache (shipped)"};
        String[] labels = {"base pipeline\nlimits, budgets, resolution,\nthe provider hop", "+ auth\nvirtual-key resolution", "+ guardrails\ninput and output\nrule chain", "+ cache\na MiniLM embedding of\neach unseen prompt"};
        String[] cat = {CANNOT_DISABLE, OPTIONAL, OPTIONAL, DOMINANT};
        double[] cum = new double[4], p99 = new double[4];
        StringBuilder src = new StringBuilder();
        Map<String, String> shipped = null;
        for (int i = 0; i < 4; i++) {
            Map<String, String> r = arm(rows, rungs[i]);
            shipped = r;
            cum[i] = Double.parseDouble(r.get("overhead_miss_p50_ms"));
            p99[i] = Double.parseDouble(r.get("overhead_miss_p99_ms"));
            src.append("  overhead.csv arm=\"").append(rungs[i]).append("\" timestamp=").append(r.get("timestamp"))
               .append(" overhead_miss_p50_ms=").append(r.get("overhead_miss_p50_ms"))
               .append(" overhead_miss_p99_ms=").append(r.get("overhead_miss_p99_ms")).append('\n');
        }
        // Increments from the CSV at full precision, then rounded for the label: subtracting the
        // rounded columns can differ in the last digit, and did once in the prose.
        double[] inc = {cum[0], cum[1] - cum[0], cum[2] - cum[1], cum[3] - cum[2]};
        double total = cum[3];
        double cacheShare = inc[3] / total * 100, optShare = (inc[1] + inc[2]) / total * 100;

        Svg s = new Svg("Feature-cost ladder: what each subsystem adds to a cache-miss request, p50, ms");
        s.comment("Source rows (docs/benchmarks-data/overhead.csv):\n" + src
                + "  bars are consecutive differences of overhead_miss_p50_ms; the last bar is the shipped total;\n"
                + "  the title's percentages are the cache bar and the auth+guardrails bars over that total");
        int top = s.header(String.format(Locale.ROOT, "The cache is %.0f%% of a miss. Auth and guardrails together are %.0f%%.", cacheShare, optShare),
                "What each subsystem adds to a cache-miss request at p50, ms, gateway minus direct; open loop at 50 req/s on Linux");
        int bottom = 400, plotH = bottom - top, left = 80, barW = 120, gap = 40;
        double max = niceCeil(total * 1.3);
        double scale = plotH / max;
        s.hGrid(left, top, W - 60, plotH, max, 5, "ms");
        double x = left + 30, base = 0;
        for (int i = 0; i < 4; i++) {
            double y0 = top + plotH - (base + inc[i]) * scale, bh = inc[i] * scale;
            s.bar(x, y0, barW, Math.max(bh, 2), cat[i]);
            s.num(x + barW / 2.0, y0 - 8, String.format(Locale.ROOT, "%s%.2f", i == 0 ? "" : "+", inc[i]), 14, "ink", "middle", true);
            s.lines(x + barW / 2.0, bottom + 20, labels[i], 12, "middle");
            if (i < 3) s.line(x + barW, y0, x + barW + gap, y0, "muted", 1, "3,3");   // the running-total connector
            if (cat[i].equals(DOMINANT)) {
                // the callout: the one fact the bar cannot say by itself
                s.word(x + barW / 2.0, y0 - 28, "on a hit this bar is gone", 12, "muted", "middle", false, true);
            }
            base += inc[i];
            x += barW + gap;
        }
        double yT = top + plotH - total * scale;
        s.bar(x, yT, barW, total * scale, "ink");
        s.num(x + barW / 2.0, yT - 8, String.format(Locale.ROOT, "%.2f", total), 14, "ink", "middle", true);
        s.lines(x + barW / 2.0, bottom + 20, "shipped total\ncache miss, p50", 12, "middle");
        s.num(W - 40, bottom + 70, String.format(Locale.ROOT, "p99 overhead by rung: %.2f / %.2f / %.2f / %.2f ms", p99[0], p99[1], p99[2], p99[3]), 11, "muted", "end", false);
        s.key(new String[][] {{CANNOT_DISABLE, "cannot be disabled"}, {OPTIONAL, "optional feature"}, {DOMINANT, "dominant cost"}});
        s.source("overhead.csv, arms 1-baseline to 4-cache (shipped), " + day(shipped) + ", gateway " + shipped.get("commit") + ", " + host(shipped));
        return s.done();
    }

    // ------------------------------------------------------------------ 2. hit vs miss, as a dumbbell

    static String hitVsMiss(List<Map<String, String>> rows) {
        Map<String, String> r = arm(rows, "4-cache (shipped)");
        String[] pct = {"p50", "p99", "p999"};
        String[] pctLabel = {"p50", "p99", "p99.9"};
        double[] miss = new double[3], hit = new double[3];
        double max = 0;
        for (int i = 0; i < 3; i++) {
            miss[i] = Double.parseDouble(r.get("overhead_miss_" + pct[i] + "_ms"));
            hit[i] = Double.parseDouble(r.get("overhead_hit_" + pct[i] + "_ms"));
            max = Math.max(max, miss[i]);
        }
        Svg s = new Svg("Cache hit versus cache miss overhead at p50, p99 and p99.9, ms");
        s.comment("Source row (docs/benchmarks-data/overhead.csv): arm=\"4-cache (shipped)\" timestamp=" + r.get("timestamp")
                + "\n  overhead_miss_{p50,p99,p999}_ms and overhead_hit_{p50,p99,p999}_ms; each line runs from the hit value to the miss value");
        int top = s.header(String.format(Locale.ROOT, "A hit saves %.1f ms at p50 and %.1f ms at p99.", miss[0] - hit[0], miss[1] - hit[1]),
                "Gateway overhead in ms, gateway minus direct. A hit is served from L1 with no embedding and no provider hop; a miss embeds the prompt, searches the index and forwards");
        int bottom = 400, left = 130, right = 60, plotW = W - left - right;
        double axisMax = niceCeil(max * 1.1);
        double scale = plotW / axisMax;
        s.vGrid(left, top, plotW, bottom - top, axisMax, 5, "ms");
        double rowGap = (bottom - top) / 3.0;
        for (int i = 0; i < 3; i++) {
            double y = top + rowGap * (i + 0.5);
            double xh = left + hit[i] * scale, xm = left + miss[i] * scale;
            s.word(left - 18, y + 5, pctLabel[i], 14, "ink", "end", true, false);
            s.line(xh, y, xm, y, "muted", 4, null);
            s.dot(xh, y, 8, CANNOT_DISABLE);
            s.dot(xm, y, 8, DOMINANT);
            // the hit value sits under its dot: beside it, it ran into the row label at p50
            s.num(xh, y + 26, String.format(Locale.ROOT, "%.2f", hit[i]), 13, "ink", "middle", true);
            s.num(xm + 14, y + 5, String.format(Locale.ROOT, "%.2f", miss[i]), 13, "ink", "start", true);
            s.num((xh + xm) / 2, y - 14, String.format(Locale.ROOT, "-%.2f ms", miss[i] - hit[i]), 12, "muted", "middle", false);
        }
        s.word(left, bottom + 52, "cache.lookup on a hit is below the 1 ms histogram floor: the hit path never computes an embedding.", 12, "muted", "start", false, false);
        s.key(new String[][] {{CANNOT_DISABLE, "hit: the base path only"}, {DOMINANT, "miss: the cache's dominant cost, then the provider hop"}});
        s.source("overhead.csv, arm 4-cache (shipped), " + day(r) + ", gateway " + r.get("commit") + ", " + host(r));
        return s.done();
    }

    // ------------------------------------------------------------------ 3. throughput

    static String throughputCeiling(List<Map<String, String>> rows) {
        int n = rows.size();
        double[] offered = new double[n], served = new double[n], p99 = new double[n], shed = new double[n];
        StringBuilder src = new StringBuilder();
        double peak = 0, lastClean = 0;
        int peakIdx = 0;
        for (int i = 0; i < n; i++) {
            Map<String, String> r = rows.get(i);
            offered[i] = Double.parseDouble(r.get("offered_rps"));
            served[i] = Double.parseDouble(r.get("served_rate_per_s"));
            p99[i] = Double.parseDouble(r.get("p99_ms"));
            shed[i] = Double.parseDouble(r.get("shed_pct"));
            if (served[i] > peak) { peak = served[i]; peakIdx = i; }
            if ("clean".equals(r.get("verdict"))) lastClean = Math.max(lastClean, offered[i]);
            src.append("  throughput.csv offered_rps=").append(r.get("offered_rps")).append(" served_rate_per_s=").append(r.get("served_rate_per_s"))
               .append(" shed_pct=").append(r.get("shed_pct")).append(" p99_ms=").append(r.get("p99_ms")).append(" verdict=").append(r.get("verdict")).append('\n');
        }
        Svg s = new Svg("Throughput ceiling: served rate and p99 against offered rate, with the shed share");
        s.comment("Source rows (docs/benchmarks-data/throughput.csv):\n" + src
                + "  x is offered rate (log); left axis served req/s (log); right axis p99 ms (log); the shaded region is offered minus served;\n"
                + "  the title's peak is the largest served_rate_per_s and the knee is the largest offered_rps whose verdict is clean");
        int top = s.header(String.format(Locale.ROOT, "Throughput tops out near %.0f req/s. Past %.0f, the excess is shed as 503.", peak, lastClean),
                "Full cache-miss path, two-minute windows per offered rate; served rate on the left axis and p99 on the right, both log; generator, stub and stores shared the same 16 cores");
        int bottom = 350, plotH = bottom - top, left = 90, right = 90, plotW = W - left - right;
        double lx0 = Math.log10(80), lx1 = Math.log10(2500);
        double ry0 = 2, ry1 = Math.log10(2500);          // left: req/s, log10 100..2500
        double my0 = 1, my1 = 4;                          // right: ms, log10 10..10000
        // gridlines on the rate axis
        for (double v : new double[] {100, 200, 300, 500, 1000, 2000}) {
            double y = top + plotH - (Math.log10(v) - ry0) / (ry1 - ry0) * plotH;
            s.line(left, y, left + plotW, y, "grid", 1, null);
            s.num(left - 10, y + 4, String.format(Locale.ROOT, "%.0f", v), 11, "muted", "end", false);
        }
        s.word(left - 10, top - 12, "served req/s", 11, "muted", "end", false, false);
        for (int e = 1; e <= 4; e++) {
            double y = top + plotH - (e - my0) / (my1 - my0) * plotH;
            s.num(left + plotW + 10, y + 4, String.format(Locale.ROOT, "%.0f", Math.pow(10, e)), 11, "muted", "start", false);
        }
        s.word(left + plotW + 10, top - 12, "p99 ms", 11, "muted", "start", false, false);
        // the shed region: between the served=offered diagonal and the served line
        StringBuilder region = new StringBuilder();
        for (int i = 0; i < n; i++) region.append(i == 0 ? "M" : "L").append(fmt(xLog(offered[i], lx0, lx1, left, plotW))).append(' ').append(fmt(yLog(offered[i], ry0, ry1, top, plotH))).append(' ');
        for (int i = n - 1; i >= 0; i--) region.append('L').append(fmt(xLog(offered[i], lx0, lx1, left, plotW))).append(' ').append(fmt(yLog(served[i], ry0, ry1, top, plotH))).append(' ');
        s.area(region.append('Z').toString(), DOMINANT, 0.16);
        // the diagonal a gateway with no ceiling would follow
        s.path(lineLog(offered, offered, lx0, lx1, left, plotW, ry0, ry1, top, plotH), "muted", 1.5, "6,4");
        s.word(xLog(offered[n - 1], lx0, lx1, left, plotW) - 10, yLog(offered[n - 1], ry0, ry1, top, plotH) + 4, "served = offered", 11, "muted", "end", false, true);
        // served
        s.path(lineLog(offered, served, lx0, lx1, left, plotW, ry0, ry1, top, plotH), OPTIONAL, 2.5, null);
        for (int i = 0; i < n; i++) s.dot(xLog(offered[i], lx0, lx1, left, plotW), yLog(served[i], ry0, ry1, top, plotH), 5, OPTIONAL);
        // the peak label goes under the plateau: above it, it sat on the rising p99 line
        s.num(xLog(offered[peakIdx], lx0, lx1, left, plotW), yLog(served[peakIdx], ry0, ry1, top, plotH) + 22, String.format(Locale.ROOT, "%.0f req/s served", peak), 12, OPTIONAL, "middle", true);
        // p99, on the right axis; labelled at the first point, the knee and the last point only
        s.path(lineLog(offered, p99, lx0, lx1, left, plotW, my0, my1, top, plotH), DOMINANT, 2.5, null);
        for (int i = 0; i < n; i++) {
            double x = xLog(offered[i], lx0, lx1, left, plotW), y = yLog(p99[i], my0, my1, top, plotH);
            s.dot(x, y, 5, DOMINANT);
            String l = String.format(Locale.ROOT, "p99 %.0f ms", p99[i]);
            if (i == 0) s.num(x + 10, y + 18, l, 12, DOMINANT, "start", false);
            else if (offered[i] == lastClean) s.num(x - 12, y - 12, l, 12, DOMINANT, "end", false);   // left of the knee, clear of its line
            else if (i == n - 1) s.num(x - 10, y - 12, l, 12, DOMINANT, "end", false);
        }
        // the knee
        double kx = xLog(lastClean, lx0, lx1, left, plotW);
        s.line(kx, top + 8, kx, bottom, "ink", 1, "2,3");
        s.word(kx + 8, top + 18, String.format(Locale.ROOT, "last clean: %.0f req/s", lastClean), 12, "ink", "start", true, false);
        // x ticks and the 503 strip under them
        for (int i = 0; i < n; i++) {
            double x = xLog(offered[i], lx0, lx1, left, plotW);
            s.num(x, bottom + 20, String.format(Locale.ROOT, "%.0f", offered[i]), 12, "ink", "middle", false);
            s.num(x, bottom + 44, String.format(Locale.ROOT, "%.0f%%", shed[i]), 12, shed[i] > 0 ? DOMINANT : "muted", "middle", shed[i] > 0);
        }
        s.word(left - 10, bottom + 20, "offered req/s", 11, "muted", "end", false, false);
        s.word(left - 10, bottom + 44, "shed as 503", 11, "muted", "end", false, false);
        s.key(new String[][] {{OPTIONAL, "served rate"}, {DOMINANT, "p99 latency, and the shaded shed region"}});
        s.source("throughput.csv, six offered rates, pointsman-sut-01 (AMD EPYC Genoa, 16 cores), 2026-09-10; latency columns cross-checked against overhead.csv sweep arms");
        return s.done();
    }

    // ------------------------------------------------------------------ 4. sessions

    static String sessions(List<Map<String, String>> rows) {
        Map<String, String> fresh = null, repeat = null;
        for (Map<String, String> r : rows) {
            if ("false".equals(r.get("repeat_sessions"))) fresh = r; else if ("true".equals(r.get("repeat_sessions"))) repeat = r;
        }
        double fp = Double.parseDouble(fresh.get("added_pct_p50")), rp = Double.parseDouble(repeat.get("added_pct_p50"));
        double fms = Double.parseDouble(fresh.get("added_p50_ms")), rms = Double.parseDouble(repeat.get("added_p50_ms"));
        double fpt = Double.parseDouble(fresh.get("added_per_turn_p50_ms")), rpt = Double.parseDouble(repeat.get("added_per_turn_p50_ms"));
        int turns = Integer.parseInt(fresh.get("turns")) * Integer.parseInt(fresh.get("sessions"));
        Svg s = new Svg("Multi-turn sessions: wall time added by the gateway, fresh versus repeated conversations");
        s.comment("Source rows (docs/benchmarks-data/session-overhead.csv):\n  repeat_sessions=false timestamp=" + fresh.get("timestamp")
                + " added_pct_p50=" + fresh.get("added_pct_p50") + " added_p50_ms=" + fresh.get("added_p50_ms") + " added_per_turn_p50_ms=" + fresh.get("added_per_turn_p50_ms")
                + "\n  repeat_sessions=true timestamp=" + repeat.get("timestamp") + " added_pct_p50=" + repeat.get("added_pct_p50") + " added_p50_ms=" + repeat.get("added_p50_ms")
                + " added_per_turn_p50_ms=" + repeat.get("added_per_turn_p50_ms") + " gateway_cache_hits=" + repeat.get("gateway_cache_hits"));
        int top = s.header(String.format(Locale.ROOT, "A repeated conversation is %.1f%% faster through the gateway. A fresh one is %.1f%% slower.", -rp, fp),
                fresh.get("sessions") + " sessions of " + fresh.get("turns") + " turns, " + fresh.get("concurrency") + " concurrent; wall time per session at p50, relative to the same session direct to the stub");
        int bottom = 410, plotH = bottom - top, left = 90, plotW = W - left - 60;
        double max = 100, zeroY = top + plotH / 2.0, scale = (plotH / 2.0) / max;
        for (int v = -100; v <= 100; v += 25) {
            double y = zeroY - v * scale;
            s.line(left, y, left + plotW, y, v == 0 ? "ink" : "grid", v == 0 ? 1.2 : 1, null);
            s.num(left - 10, y + 4, (v > 0 ? "+" : "") + v + "%", 11, "muted", "end", false);
        }
        double bw = 200, x1 = left + 120, x2 = left + 460;
        // fresh: up, the cost
        double fh = fp * scale;
        s.bar(x1, zeroY - fh, bw, fh, DOMINANT);
        String fl = String.format(Locale.ROOT, "%+.1f%%  (%+.0f ms)", fp, fms);
        if (fh >= 24) s.num(x1 + bw / 2, zeroY - fh / 2 + 5, fl, 13, "onbar", "middle", true);
        else s.num(x1 + bw / 2, zeroY - fh - 8, fl, 13, "ink", "middle", true);
        s.lines(x1 + bw / 2, bottom + 24, "fresh conversation\nevery turn reaches the provider", 12, "middle");
        s.num(x1 + bw / 2, bottom + 58, String.format(Locale.ROOT, "%+.1f ms per turn", fpt), 12, "muted", "middle", false);
        // repeated: down, the payoff
        double rh = -rp * scale;
        s.bar(x2, zeroY, bw, rh, OPTIONAL);
        s.num(x2 + bw / 2, zeroY + rh / 2 + 5, String.format(Locale.ROOT, "%+.1f%%  (%+.0f ms)", rp, rms), 13, "onbar", "middle", true);
        s.lines(x2 + bw / 2, bottom + 24, "repeated conversation\n" + repeat.get("gateway_cache_hits") + " of " + turns + " turns answered by the cache", 12, "middle");
        s.num(x2 + bw / 2, bottom + 58, String.format(Locale.ROOT, "%+.1f ms per turn", rpt), 12, "muted", "middle", false);
        s.key(new String[][] {{DOMINANT, "cost: the embedding on every turn"}, {OPTIONAL, "payoff: the cache answering instead of the provider"}});
        s.source("session-overhead.csv, both rows, " + day(fresh) + ", gateway " + fresh.get("commit") + ", " + host(fresh));
        return s.done();
    }

    // ------------------------------------------------------------------ 5. per stage, as range bars

    static String perStage(List<Map<String, String>> rows) {
        Map<String, String> r = arm(rows, "per-stage shipped (linux)");
        Map<String, double[]> stage = new LinkedHashMap<>();
        for (String tok : r.get("stages_miss_ms").split(" ")) {
            String[] kv = tok.split("="), q = kv[1].split("/");
            stage.put(kv[0], new double[] {Double.parseDouble(q[0]), Double.parseDouble(q[1])});
        }
        // pipeline order, and the category each stage belongs to
        String[][] order = {
            {"identity.auth", OPTIONAL}, {"model.resolve", CANNOT_DISABLE}, {"ratelimit.reserve", CANNOT_DISABLE},
            {"guardrail.input", OPTIONAL}, {"cache.lookup", DOMINANT}, {"router.select", CANNOT_DISABLE},
            {"provider.attempt", CANNOT_DISABLE}, {"guardrail.output", OPTIONAL}, {"ledger.write", CANNOT_DISABLE}};
        double max = 0;
        int belowFloor = 0;
        for (String[] o : order) {
            double[] q = stage.get(o[0]);
            max = Math.max(max, q[1]);
            if (q[0] <= 0.5 && q[1] <= 1.0) belowFloor++;
        }
        double missP50 = Double.parseDouble(r.get("miss_p50_ms"));
        double cacheP50 = stage.get("cache.lookup")[0];
        Svg s = new Svg("Per-stage latency on the cache-miss path, p50 and p99, ms, in pipeline order");
        s.comment("Source row (docs/benchmarks-data/overhead.csv): arm=\"per-stage shipped (linux)\" timestamp=" + r.get("timestamp")
                + "\n  stages_miss_ms=" + r.get("stages_miss_ms") + "\n  miss_p50_ms=" + r.get("miss_p50_ms")
                + "\n  a stage at exactly 0.50/0.99 is below the timer's 1 ms histogram floor and is drawn as a stub, not a bar");
        int top = s.header(String.format(Locale.ROOT, "cache.lookup is %.1f ms of a %.1f ms miss. %s of nine stages sit below the 1 ms floor.", cacheP50, missP50, words(belowFloor)),
                "Per-stage p50 (solid) and p99 (the faded extension), ms, on the cache-miss leg, in pipeline order from top to bottom");
        int left = 230, right = 200, plotW = W - left - right, rowH = 32;
        int bottom = top + order.length * rowH;
        double axisMax = niceCeil(max * 1.05);
        double scale = plotW / axisMax;
        s.vGrid(left, top, plotW, bottom - top, axisMax, 5, "ms");
        for (int i = 0; i < order.length; i++) {
            String name = order[i][0], cat = order[i][1];
            double[] q = stage.get(name);
            double y = top + i * rowH + rowH / 2.0;
            s.word(left - 14, y + 5, (i + 1) + "  " + name, 13, "ink", "end", false, false);
            boolean floor = q[0] <= 0.5 && q[1] <= 1.0;
            if (floor) {
                s.line(left, y, left + 18, y, cat, 3, "2,3");
                s.word(left + 26, y + 4, "below the 1 ms floor", 11, "muted", "start", false, true);
                continue;
            }
            s.barA(left, y - 9, q[1] * scale, 18, cat, 0.35);
            s.bar(left, y - 9, q[0] * scale, 18, cat);
            s.num(left + q[1] * scale + 10, y + 4, String.format(Locale.ROOT, "%.2f / %.2f", q[0], q[1]), 12, "ink", "start", false);
        }
        s.word(left + plotW + 10, top - 12, "p50 / p99", 11, "muted", "start", false, false);
        s.word(left, bottom + 54, "No stage nests inside another: p50s are roughly additive, p99s are not. provider.attempt and router.select are miss-only.", 11, "muted", "start", false, false);
        s.key(new String[][] {{CANNOT_DISABLE, "cannot be disabled"}, {OPTIONAL, "optional feature"}, {DOMINANT, "dominant cost (the embedding)"}});
        s.source("overhead.csv, arm per-stage shipped (linux), " + day(r) + ", gateway " + r.get("commit") + ", " + host(r));
        return s.done();
    }

    // ------------------------------------------------------------------ helpers

    static Map<String, String> arm(List<Map<String, String>> rows, String arm) {
        Map<String, String> last = null;
        for (Map<String, String> r : rows) if (arm.equals(r.get("arm"))) last = r;   // latest row wins
        if (last == null) throw new IllegalStateException("no row with arm=\"" + arm + "\"");
        return last;
    }

    static String day(Map<String, String> r) { return r.get("timestamp").substring(0, 10); }

    static String host(Map<String, String> r) {
        String cpu = r.get("cpu");
        return "pointsman-sut-01" + (cpu == null || cpu.isBlank() ? "" : " (" + cpu.replace(" Processor", "").replace("EPYC-Genoa", "EPYC Genoa") + ", 16 cores)");
    }

    static String words(int n) {
        String[] w = {"Zero", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine"};
        return n >= 0 && n < w.length ? w[n] : Integer.toString(n);
    }

    static double niceCeil(double v) {
        double mag = Math.pow(10, Math.floor(Math.log10(v)));
        for (double m : new double[] {1, 1.5, 2, 2.5, 3, 4, 5, 6, 8, 10}) if (v <= m * mag) return m * mag;
        return 10 * mag;
    }

    static double xLog(double v, double lx0, double lx1, int left, int plotW) { return left + (Math.log10(v) - lx0) / (lx1 - lx0) * plotW; }
    static double yLog(double v, double ly0, double ly1, int top, int plotH) { return top + plotH - (Math.log10(v) - ly0) / (ly1 - ly0) * plotH; }

    static String lineLog(double[] xs, double[] ys, double lx0, double lx1, int left, int plotW, double ly0, double ly1, int top, int plotH) {
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < xs.length; i++) {
            d.append(i == 0 ? "M" : "L").append(fmt(xLog(xs[i], lx0, lx1, left, plotW))).append(' ').append(fmt(yLog(ys[i], ly0, ly1, top, plotH))).append(' ');
        }
        return d.toString();
    }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.1f", v); }

    static void write(Path p, String svg) throws IOException {
        for (int i = 0; i < svg.length(); i++) {
            if (svg.charAt(i) > 126) throw new IllegalStateException("non-ASCII character in " + p.getFileName() + " at " + i);
        }
        Files.writeString(p, svg, StandardCharsets.US_ASCII);
    }

    /**
     * A tiny SVG writer with the shared frame. Colours are CSS custom properties declared in the
     * document's own stylesheet, with a dark palette under {@code prefers-color-scheme: dark};
     * the writer refers to them by class, never by literal.
     */
    static final class Svg {
        private static final String STYLE = String.join("\n",
            "<style>",
            ":root{--bg:#ffffff;--ink:#1a202c;--muted:#6b7280;--grid:#e5e7eb;--onbar:#ffffff;--base:#64748b;--opt:#4f46e5;--dom:#d97706}",
            "@media (prefers-color-scheme: dark){:root{--bg:#0f172a;--ink:#e5e7eb;--muted:#9ca3af;--grid:#334155;--onbar:#0f172a;--base:#94a3b8;--opt:#818cf8;--dom:#fbbf24}}",
            ".t{font-family:system-ui,-apple-system,'Segoe UI',Roboto,Inter,Helvetica,Arial,sans-serif}",
            ".n{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,'Liberation Mono',monospace;font-variant-numeric:tabular-nums}",
            ".f-ink{fill:var(--ink)}.f-muted{fill:var(--muted)}.f-onbar{fill:var(--onbar)}.f-grid{fill:var(--grid)}",
            ".f-base{fill:var(--base)}.f-opt{fill:var(--opt)}.f-dom{fill:var(--dom)}",
            ".s-ink{stroke:var(--ink)}.s-muted{stroke:var(--muted)}.s-grid{stroke:var(--grid)}",
            ".s-base{stroke:var(--base)}.s-opt{stroke:var(--opt)}.s-dom{stroke:var(--dom)}",
            "</style>");
        private final StringBuilder b = new StringBuilder();

        Svg(String description) {
            b.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ").append(W).append(' ').append(H)
             .append("\" role=\"img\" aria-label=\"").append(esc(description)).append("\">\n");
        }
        void comment(String text) { b.append("<!-- GENERATED by dev.pointsman.loadtest.charts.BenchmarkCharts. Do not hand-edit; regenerate.\n").append(esc(text)).append("\n-->\n"); }

        /** Title (the finding) and subtitle (the axes). Returns the y where the plot may begin. */
        int header(String title, String subtitle) {
            b.append(STYLE).append('\n');
            b.append("<rect width=\"").append(W).append("\" height=\"").append(H).append("\" style=\"fill:var(--bg)\"/>\n");
            List<String> lines = splitTitle(title);
            int y = 38;
            for (String l : lines) { word(24, y, l, 22, "ink", "start", true, false); y += 28; }
            List<String> sub = wrap(subtitle, 150);
            for (String l : sub) { word(24, y, l, 13, "muted", "start", false, false); y += 18; }
            return y + 26;
        }
        static List<String> splitTitle(String t) {
            List<String> out = new ArrayList<>();
            if (t.length() <= 64) { out.add(t); return out; }
            int cut = t.indexOf(". ", t.length() / 3);
            if (cut < 0 || cut > t.length() - 8) { out.add(t); return out; }
            out.add(t.substring(0, cut + 1));
            out.add(t.substring(cut + 2));
            return out;
        }
        static List<String> wrap(String t, int width) {
            List<String> out = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            for (String w : t.split(" ")) {
                if (cur.length() + w.length() + 1 > width) { out.add(cur.toString()); cur.setLength(0); }
                if (cur.length() > 0) cur.append(' ');
                cur.append(w);
            }
            if (cur.length() > 0) out.add(cur.toString());
            return out;
        }
        void bar(double x, double y, double wd, double ht, String cls) { barA(x, y, wd, ht, cls, 1); }
        void barA(double x, double y, double wd, double ht, String cls, double opacity) {
            b.append("<rect x=\"").append(fmt(x)).append("\" y=\"").append(fmt(y)).append("\" width=\"").append(fmt(wd)).append("\" height=\"").append(fmt(ht))
             .append("\" rx=\"3\" class=\"f-").append(cls).append('"');
            if (opacity < 1) b.append(" fill-opacity=\"").append(fmt(opacity)).append('"');
            b.append("/>\n");
        }
        void line(double x1, double y1, double x2, double y2, String cls, double sw, String dash) {
            b.append("<line x1=\"").append(fmt(x1)).append("\" y1=\"").append(fmt(y1)).append("\" x2=\"").append(fmt(x2)).append("\" y2=\"").append(fmt(y2))
             .append("\" class=\"s-").append(cls).append("\" stroke-width=\"").append(fmt(sw)).append("\" stroke-linecap=\"round\"");
            if (dash != null) b.append(" stroke-dasharray=\"").append(dash).append('"');
            b.append("/>\n");
        }
        void path(String d, String cls, double sw, String dash) {
            b.append("<path d=\"").append(d.trim()).append("\" fill=\"none\" class=\"s-").append(cls).append("\" stroke-width=\"").append(fmt(sw)).append("\" stroke-linejoin=\"round\" stroke-linecap=\"round\"");
            if (dash != null) b.append(" stroke-dasharray=\"").append(dash).append('"');
            b.append("/>\n");
        }
        void area(String d, String cls, double opacity) {
            b.append("<path d=\"").append(d.trim()).append("\" class=\"f-").append(cls).append("\" fill-opacity=\"").append(fmt(opacity)).append("\" stroke=\"none\"/>\n");
        }
        void dot(double x, double y, double r, String cls) {
            b.append("<circle cx=\"").append(fmt(x)).append("\" cy=\"").append(fmt(y)).append("\" r=\"").append(fmt(r)).append("\" class=\"f-").append(cls).append("\"/>\n");
        }
        /** A word or phrase: sans-serif. */
        void word(double x, double y, String t, int size, String cls, String anchor, boolean bold, boolean italic) { text(x, y, t, size, "t f-" + cls, anchor, bold, italic); }
        /** A number, or a label that is mostly a number: monospace with tabular figures. */
        void num(double x, double y, String t, int size, String cls, String anchor, boolean bold) { text(x, y, t, size, "n f-" + cls, anchor, bold, false); }
        private void text(double x, double y, String t, int size, String cls, String anchor, boolean bold, boolean italic) {
            b.append("<text x=\"").append(fmt(x)).append("\" y=\"").append(fmt(y)).append("\" font-size=\"").append(size)
             .append("\" text-anchor=\"").append(anchor).append("\" class=\"").append(cls).append('"');
            if (bold) b.append(" font-weight=\"600\"");
            if (italic) b.append(" font-style=\"italic\"");
            b.append('>').append(esc(t)).append("</text>\n");
        }
        void lines(double x, double y, String t, int size, String anchor) {
            String[] ls = t.split("\n");
            for (int i = 0; i < ls.length; i++) word(x, y + i * (size + 4), ls[i], size, i == 0 ? "ink" : "muted", anchor, i == 0, false);
        }
        /** Horizontal gridlines with tick labels on the left; no axis line. */
        void hGrid(int left, int top, int right, int plotH, double max, int ticks, String unit) {
            for (int i = 0; i <= ticks; i++) {
                double v = max * i / ticks, y = top + plotH - v / max * plotH;
                line(left, y, right, y, "grid", 1, null);
                num(left - 10, y + 4, tick(v), 11, "muted", "end", false);
            }
            word(left - 10, top - 12, unit, 11, "muted", "end", false, false);
        }
        /** Vertical gridlines with tick labels underneath; no axis line. */
        void vGrid(int left, int top, int plotW, int plotH, double max, int ticks, String unit) {
            for (int i = 0; i <= ticks; i++) {
                double v = max * i / ticks, x = left + v / max * plotW;
                line(x, top, x, top + plotH, "grid", 1, null);
                // the unit rides the last tick; on its own line it collided with the footnote
                num(x, top + plotH + 18, tick(v) + (i == ticks ? " " + unit : ""), 11, "muted", "middle", false);
            }
        }
        static String tick(double v) { return String.format(Locale.ROOT, v == Math.floor(v) ? "%.0f" : "%.1f", v); }
        /** The category key, one line in the footer. */
        void key(String[][] items) {
            double cx = 24;
            for (String[] it : items) {
                b.append("<circle cx=\"").append(fmt(cx + 6)).append("\" cy=\"").append(FOOTER_KEY_Y - 4).append("\" r=\"6\" class=\"f-").append(it[0]).append("\"/>\n");
                word(cx + 18, FOOTER_KEY_Y, it[1], 12, "ink", "start", false, false);
                cx += 18 + it[1].length() * 6.4 + 28;
            }
        }
        /** The provenance line, last in the footer, below the key. */
        void source(String t) { word(24, FOOTER_SOURCE_Y, "source: " + t, 11, "muted", "start", false, false); }
        String done() { b.append("</svg>\n"); return b.toString(); }
        static String esc(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }
    }

    /** RFC 4180 enough for these files: quoted fields, doubled quotes, commas inside quotes. */
    static final class Csv {
        static List<Map<String, String>> read(Path p) throws IOException {
            List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
            List<String> header = split(lines.get(0));
            List<Map<String, String>> rows = new ArrayList<>();
            for (int i = 1; i < lines.size(); i++) {
                if (lines.get(i).isBlank()) continue;
                List<String> f = split(lines.get(i));
                Map<String, String> row = new LinkedHashMap<>();
                for (int c = 0; c < header.size(); c++) row.put(header.get(c), c < f.size() ? f.get(c) : "");
                rows.add(row);
            }
            return rows;
        }
        static List<String> split(String line) {
            List<String> out = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            boolean q = false;
            for (int i = 0; i < line.length(); i++) {
                char ch = line.charAt(i);
                if (q) {
                    if (ch == '"') { if (i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; } else q = false; }
                    else cur.append(ch);
                } else if (ch == '"') q = true;
                else if (ch == ',') { out.add(cur.toString()); cur.setLength(0); }
                else cur.append(ch);
            }
            out.add(cur.toString());
            return out;
        }
    }

    private BenchmarkCharts() { }
}
