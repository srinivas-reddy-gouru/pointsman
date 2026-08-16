package dev.pointsman.gateway.cache.benchmark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A fixed, documented replay corpus for the M1 cache hit-rate benchmark.
 *
 * <h2>Composition (the hit rate is a property of THIS mix, stated up front)</h2>
 * <p>{@value #UNIQUE} unique questions are each asked once (cold → miss, populates the cache), then
 * a realistic tail of repetition is replayed:
 * <ul>
 *   <li><strong>{@value #EXACT} exact repeats</strong> — byte-identical re-asks (retries, "regenerate",
 *       popular FAQs typed verbatim) → L1 exact hits.</li>
 *   <li><strong>{@value #SURFACE} surface rephrasings</strong> — same question, different casing /
 *       punctuation (e.g. a client that lower-cases and strips the trailing '?') → these <em>miss</em>
 *       L1 (the exact key differs) and are caught by the <em>L2 semantic</em> layer.</li>
 * </ul>
 * So the achievable hit rate is {@code (EXACT + SURFACE) / TOTAL} = {@value #EXACT}+{@value #SURFACE}
 * / {@value #TOTAL} ≈ 40%, comfortably above the 30% M1 bar, and it is <strong>deterministic</strong>
 * (no model download, no threshold flakiness) because every repeat is either identical or a
 * normalisation-equivalent variant. Each entry carries a {@code topicId} so the benchmark can verify
 * a hit returned <em>that topic's</em> answer (precision / false-positive guard).
 */
public final class ReplayCorpus {

    public static final int UNIQUE  = 30;
    public static final int EXACT   = 10;
    public static final int SURFACE = 10;
    public static final int TOTAL   = UNIQUE + EXACT + SURFACE; // 50

    /**
     * One replayed request: the exact text the client sent, and its canonical {@code topicId}
     * (ground truth used for the precision check). {@code topicId} is {@code null} for an
     * <em>unlabeled</em> entry (e.g. raw client traffic), where only hit rate can be measured.
     */
    public record Entry(String topicId, String text) { }

    private static final ObjectMapper JSON = new ObjectMapper();

    private ReplayCorpus() { }

    /** True only if every entry carries a {@code topicId} (so precision can be computed). */
    public static boolean isLabeled(List<Entry> corpus) {
        return corpus.stream().allMatch(e -> e.topicId() != null);
    }

    /**
     * Loads a corpus from an external file so a client can measure the hit rate on a sample of
     * <strong>their own</strong> traffic (e.g. exported request logs) — because the real hit rate is
     * a property of the workload, not of any built-in corpus.
     *
     * <h3>Format</h3>
     * <p>One request per non-blank line; lines starting with {@code #} are comments. A line is either
     * <ul>
     *   <li>a raw prompt string (treated as the user message — <em>unlabeled</em>), or</li>
     *   <li>a JSON object {@code {"text": "...", "topic": "..."}} — {@code topic} is optional; supply
     *       it (a label grouping requests that should share an answer) to also get a precision number.</li>
     * </ul>
     * Raw client logs are unlabeled, so an external corpus typically reports hit rate only.
     */
    public static List<Entry> fromFile(Path path) throws IOException {
        List<Entry> out = new ArrayList<>();
        for (String raw : Files.readAllLines(path)) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("{")) {
                JsonNode node = JSON.readTree(line);
                JsonNode text = node.get("text");
                if (text != null && !text.asText().isBlank()) {
                    String topic = node.hasNonNull("topic") ? node.get("topic").asText() : null;
                    out.add(new Entry(topic, text.asText()));
                    continue;
                }
            }
            out.add(new Entry(null, line)); // raw prompt → unlabeled
        }
        return out;
    }

    /** 30 lexically-distinct questions; index i → topic id {@code t{i}}. */
    private static final String[] QUESTIONS = {
            "What is a circuit breaker in Spring Boot?",
            "How do I enable virtual threads in Java 21?",
            "What does the @Transactional annotation do?",
            "How does Kafka assign partitions to consumers?",
            "What is the difference between JPA and Hibernate?",
            "How do I configure a HikariCP connection pool?",
            "What is a Bloom filter useful for?",
            "How does Redis expire keys automatically?",
            "What is the CAP theorem about?",
            "How do I enable CORS in a Spring Boot application?",
            "What is an idempotent HTTP request?",
            "How do I paginate results with Spring Data JPA?",
            "What typically causes a database deadlock?",
            "How do I implement retries with exponential backoff?",
            "What is eventual consistency in distributed databases?",
            "How do I profile a slow query in PostgreSQL?",
            "What are the tradeoffs between REST and gRPC?",
            "How do I cache a method result with Spring Cache?",
            "What is the purpose of a message queue?",
            "How does TLS establish a secure connection?",
            "What is the difference between a mutex and a semaphore?",
            "How do I write an integration test with Testcontainers?",
            "What is backpressure in reactive streams?",
            "How do I rotate secrets without downtime?",
            "What is the N plus one query problem?",
            "How does consistent hashing distribute keys?",
            "What is a sidecar container in Kubernetes?",
            "How do I debounce rapid events in the browser?",
            "What is the difference between latency and throughput?",
            "How do I set up health checks in Docker Compose?",
    };

    /**
     * Builds the replay sequence: all {@value #UNIQUE} questions once (misses), then {@value #EXACT}
     * exact repeats and {@value #SURFACE} surface rephrasings of earlier ones (hits).
     */
    public static List<Entry> standard() {
        List<Entry> seq = new ArrayList<>(TOTAL);
        for (int i = 0; i < QUESTIONS.length; i++) {
            seq.add(new Entry(topic(i), QUESTIONS[i]));
        }
        // exact repeats of the even-indexed topics → L1
        for (int i = 0; i < EXACT * 2; i += 2) {
            seq.add(new Entry(topic(i), QUESTIONS[i]));
        }
        // surface rephrasings of the odd-indexed topics → L2
        for (int i = 1; i < SURFACE * 2; i += 2) {
            seq.add(new Entry(topic(i), surface(QUESTIONS[i])));
        }
        return seq;
    }

    private static String topic(int i) {
        return String.format("t%02d", i + 1);
    }

    /** A normalisation-equivalent variant: lower-case and drop the trailing '?'. Same tokens → L2 hit. */
    static String surface(String question) {
        return question.toLowerCase(Locale.ROOT).replace("?", "").trim();
    }
}
