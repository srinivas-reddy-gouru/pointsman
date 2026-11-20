package dev.pointsman.gateway.cache.benchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReplayCorpusTest {

    @Test
    void builtInCorpusHasTheDocumentedShapeAndIsLabeled() {
        List<ReplayCorpus.Entry> corpus = ReplayCorpus.standard();
        assertThat(corpus).hasSize(ReplayCorpus.TOTAL);
        assertThat(ReplayCorpus.isLabeled(corpus)).isTrue();
    }

    @Test
    void fromFileParsesRawLinesAsUnlabeledPromptsSkippingBlanksAndComments(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("traffic.txt");
        Files.writeString(file, """
                # a comment
                What is a circuit breaker in Spring Boot?

                How do I enable virtual threads in Java 21?
                """);

        List<ReplayCorpus.Entry> corpus = ReplayCorpus.fromFile(file);

        assertThat(corpus).hasSize(2);
        assertThat(corpus.get(0).text()).isEqualTo("What is a circuit breaker in Spring Boot?");
        assertThat(corpus.get(0).topicId()).isNull();        // raw line → unlabeled
        assertThat(ReplayCorpus.isLabeled(corpus)).isFalse(); // → hit-rate-only, no precision
    }

    @Test
    void fromFileParsesJsonLinesWithOptionalTopicLabel(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("traffic.jsonl");
        Files.writeString(file, """
                {"text":"What is a circuit breaker?","topic":"cb"}
                {"text":"Explain the circuit breaker pattern","topic":"cb"}
                {"text":"unlabeled question here"}
                """);

        List<ReplayCorpus.Entry> corpus = ReplayCorpus.fromFile(file);

        assertThat(corpus).hasSize(3);
        assertThat(corpus.get(0).topicId()).isEqualTo("cb");
        assertThat(corpus.get(1).topicId()).isEqualTo("cb"); // same label → these should share an answer
        assertThat(corpus.get(2).topicId()).isNull();
        assertThat(ReplayCorpus.isLabeled(corpus)).isFalse(); // one entry unlabeled → whole corpus unlabeled
    }
}
