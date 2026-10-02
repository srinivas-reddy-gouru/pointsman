package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * READ-ONLY bounded reconciliation of a run's evidence (2 October 2026), for post-run analysis and reassessment. It
 * never writes into the evidence: the rendered report, a JSON dump (verdict, input problems, every category with its
 * severity, exact count, sample keys and the file holding ALL its keys), the engine's statistics and a receipt go to
 * OUT_DIR. Complete identities never depend on Report.SAMPLE_LIMIT, so no "unbounded" second replay is ever needed.
 * Exit: 0 RECONCILED, 30 rules broken or unexplained gaps, 31 inputs incomplete, 32 the engine itself failed (the
 * receipt says why). usage: BoundedReconcilerMain EVIDENCE OUT_DIR
 */
public final class BoundedReconcilerMain {

    /** One key file per category; NOTE keys only when asked (RECONCILE_NOTE_KEYS=1): a 24-hour run has millions. */
    static final class KeyFiles implements Reconciler.Report.KeySink, AutoCloseable {
        private final Path dir;
        private final boolean notes;
        private final Map<String, BufferedWriter> writers = new LinkedHashMap<>();
        final Map<String, Long> written = new LinkedHashMap<>();

        KeyFiles(Path dir, boolean notes) throws IOException {
            this.dir = Files.createDirectories(dir);
            this.notes = notes || SoakScenario.env("RECONCILE_NOTE_KEYS", "0").equals("1");
        }

        @Override
        public void accept(String category, String level, String key) {
            if (Reconciler.NOTE.equals(level) && !notes) return;
            try {
                BufferedWriter w = writers.get(category);
                if (w == null) {
                    w = Files.newBufferedWriter(dir.resolve(category + ".keys"), StandardCharsets.UTF_8);
                    writers.put(category, w);
                }
                w.write(key.replace('\n', ' '));
                w.write('\n');
                written.merge(category, 1L, Long::sum);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        boolean streamed(String category, String level) { return !Reconciler.NOTE.equals(level) || notes; }

        @Override
        public void close() throws IOException {
            for (BufferedWriter w : writers.values()) w.close();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("usage: BoundedReconcilerMain EVIDENCE OUT_DIR");
            System.exit(2);
        }
        System.exit(run(Path.of(args[0]), Path.of(args[1]), Reconciler.Options.fromEnv(), BoundedReconciler.Budget.fromSystem()));
    }

    /** The whole command, returning its exit status; main only adds the environment and System.exit. */
    static int run(Path evidenceArg, Path outArg, Reconciler.Options options, BoundedReconciler.Budget budget)
            throws IOException {
        Path evidence = evidenceArg.toAbsolutePath().normalize();
        Path out = outArg.toAbsolutePath().normalize();
        if (out.startsWith(evidence)) throw new IllegalArgumentException("OUT_DIR must not be inside the evidence");
        Files.createDirectories(out);
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("tool", "BoundedReconcilerMain");
        receipt.put("evidence", evidence.toString());
        receipt.put("started", Instant.now().toString());
        ObjectMapper json = new ObjectMapper();
        receipt.put("budget", Map.of("bucket_bytes", budget.bucketBytes(), "max_buckets", budget.maxBuckets(),
                "max_rows_per_bucket", budget.maxRowsPerBucket(), "max_journal_records", budget.maxJournalRecords(),
                "work_root", budget.workRoot().toString(), "max_heap_bytes", Runtime.getRuntime().maxMemory()));
        long t0 = System.nanoTime();
        Reconciler.Report report;
        KeyFiles keys = new KeyFiles(out.resolve("categories"), false);
        // RECONCILE_ENGINE=memory runs the in-memory engine into the same files, for differential runs at a scale
        // the in-memory engine can still hold; its key files then hold only what its report sampled
        boolean memory = SoakScenario.env("RECONCILE_ENGINE", "bounded").equals("memory");
        receipt.put("engine", memory ? "memory" : "bounded");
        try (keys) {
            report = memory ? Reconciler.reconcileInMemory(evidence, options)
                    : BoundedReconciler.reconcile(evidence, options, budget, keys);
        } catch (Throwable e) {
            receipt.put("outcome", "ENGINE FAILED");
            receipt.put("error", e.toString());
            receipt.put("elapsed_s", (System.nanoTime() - t0) / 1e9);
            json.writerWithDefaultPrettyPrinter().writeValue(out.resolve("receipt.json").toFile(), receipt);
            System.out.println("RECONCILIATION ENGINE FAILED: " + e);
            return 32;
        }
        String text = Reconciler.render(evidence, report, options.requireReceipts());
        Files.writeString(out.resolve("reconciliation.bounded.txt"), text, StandardCharsets.UTF_8);
        Map<String, Object> dump = new LinkedHashMap<>();
        dump.put("verdict", report.verdict());
        dump.put("input_problems", report.inputProblems());
        dump.put("pre_admission_codes", options.preAdmissionCodes());
        Map<String, Object> categories = new LinkedHashMap<>();
        for (String c : report.categories()) {
            Map<String, Object> e = new LinkedHashMap<>();
            String level = report.severityOf(c);
            e.put("severity", level);
            e.put("count", report.count(c));
            e.put("sample_keys", report.keys(c));
            boolean streamed = !memory && keys.streamed(c, level);
            e.put("keys_file", streamed ? "categories/" + c + ".keys" : null);
            e.put("keys_complete", streamed && keys.written.getOrDefault(c, 0L) == report.count(c));
            categories.put(c, e);
        }
        dump.put("categories", categories);
        dump.put("money", new java.util.TreeMap<>(report.moneyView()));
        dump.put("populations", new java.util.TreeMap<>(report.populationsView()));
        json.writerWithDefaultPrettyPrinter().writeValue(out.resolve("reconciliation.bounded.json").toFile(), dump);
        BoundedReconciler.Stats stats = memory ? new BoundedReconciler.Stats() : BoundedReconciler.LAST.get();
        receipt.put("outcome", report.verdict());
        receipt.put("elapsed_s", (System.nanoTime() - t0) / 1e9);
        receipt.put("buckets", stats.buckets);
        receipt.put("largest_bucket_rows", stats.largestBucketRows);
        receipt.put("rows_bucketed", stats.rows);
        receipt.put("refused_buckets", stats.refusedBuckets);
        json.writerWithDefaultPrettyPrinter().writeValue(out.resolve("receipt.json").toFile(), receipt);
        System.out.println("bounded reconciliation verdict " + report.verdict());
        return !report.inputProblems().isEmpty() ? 31 : report.qualifies() ? 0 : 30;
    }
}
