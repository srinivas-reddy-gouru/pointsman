package dev.pointsman.gateway.tenancy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UsageJournalEpochIntegrationTest {
    @TempDir Path root;
    private UsageEvent event() {
        return new UsageEvent(null, null, null, UUID.randomUUID(), "model", "provider",
                10, 20, 30, new BigDecimal("0.123456"), false, "trace", 200, null, 42L,
                null, "UPSTREAM", UUID.randomUUID(), "OBSERVED");
    }
    private Path record(String name) throws IOException {
        try (var paths = Files.walk(root, 2)) {
            return paths.filter(p -> p.getFileName().toString().equals(name)).findFirst().orElseThrow();
        }
    }
    @Test void replacementWriteFailureDoesNotReleaseExistingObligation() throws Exception {
        var repo = mock(UsageEventRepository.class);
        try (var journal = new UsageJournal(repo, new SimpleMeterRegistry(), root.toString(), 1)) {
            var event = event(); journal.append(event);
            Path record = record(event.getEventId() + ".json"); byte[] original = Files.readAllBytes(record);
            journal.flushGate(base -> { throw new IllegalStateException("injected before fsync"); });
            assertThatThrownBy(() -> journal.append(event)).isInstanceOf(IllegalStateException.class);
            assertThat(Files.readAllBytes(record)).isEqualTo(original);
            assertThat(journal.pending()).isEqualTo(1);
            assertThatThrownBy(() -> journal.append(event())).isInstanceOf(UsageJournal.JournalUnavailableException.class);
            journal.flushGate(base -> { }); journal.replay();
            verify(repo).saveAndFlush(argThat(row -> row.getEventId().equals(event.getEventId())));
            assertThat(journal.pending()).isZero();
        }
    }
    @Test void replayCannotReadRecordBetweenRenameAndDirectoryForce() throws Exception {
        var repo = mock(UsageEventRepository.class);
        try (var journal = new UsageJournal(repo, new SimpleMeterRegistry(), root.toString(), 10);
             var pool = Executors.newSingleThreadExecutor()) {
            CountDownLatch renamed = new CountDownLatch(1), release = new CountDownLatch(1);
            journal.epochGate((point, path) -> {
                if (point.equals("afterRename")) {
                    renamed.countDown();
                    try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("barrier timeout"); }
                    catch (InterruptedException e) { throw new IOException(e); }
                }
            });
            Future<?> writer = pool.submit(() -> journal.append(event()));
            try {
                assertThat(renamed.await(5, TimeUnit.SECONDS)).isTrue();
                journal.replay(); verifyNoInteractions(repo);
            } finally { release.countDown(); writer.get(5, TimeUnit.SECONDS); }
            journal.replay(); verify(repo).saveAndFlush(any(UsageEvent.class));
            assertThat(journal.pending()).isZero();
        }
    }
    @Test void conflictingSettlementsPreserveEveryOriginalAndRefuseBoot() throws Exception {
        var repo = mock(UsageEventRepository.class);
        String name;
        try (var journal = new UsageJournal(repo, new SimpleMeterRegistry(), root.toString(), 10)) {
            var event = event(); journal.append(event); name = event.getEventId() + ".json";
        }
        Path epochRecord = record(name);
        String original = Files.readString(epochRecord);
        String conflict = original.replace("0.123456", "0.654321");
        assertThat(conflict).isNotEqualTo(original);
        Files.writeString(root.resolve(name), conflict);
        assertThatThrownBy(() -> new UsageJournal(repo, new SimpleMeterRegistry(), root.toString(), 10))
                .isInstanceOf(IOException.class).hasMessageContaining("Conflicting");
        assertThat(Files.readString(epochRecord)).isEqualTo(original);
        assertThat(Files.readString(root.resolve(name))).isEqualTo(conflict);
    }
    @Test void identicalSettlementsRecoverOnceAcrossLegacyAndEpoch() throws Exception {
        var repo = mock(UsageEventRepository.class);
        String name;
        try (var journal = new UsageJournal(repo, new SimpleMeterRegistry(), root.toString(), 10)) {
            var event = event(); journal.append(event); name = event.getEventId() + ".json";
        }
        Files.copy(record(name), root.resolve(name));
        try (var journal = new UsageJournal(repo, new SimpleMeterRegistry(), root.toString(), 10)) {
            assertThat(journal.pending()).isEqualTo(1);
            journal.replay(); assertThat(journal.pending()).isZero();
            verify(repo, times(1)).saveAndFlush(any(UsageEvent.class));
        }
    }
    @Test void downgradeCheckerRejectsRealJvmOwnerAndPassesOnlyAfterClose() throws Exception {
        Path here = Path.of(System.getProperty("user.dir"));
        Path helper = here.resolve("load-test/journal-records.py");
        if (!Files.exists(helper)) helper = here.resolve("../load-test/journal-records.py").normalize();
        assertThat(helper).exists();
        try (var journal = new UsageJournal(mock(UsageEventRepository.class), new SimpleMeterRegistry(), root.toString(), 10)) {
            var process = new ProcessBuilder("python3", helper.toString(), root.toString(), "drain").redirectErrorStream(true).start();
            assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isEqualTo(2);
            assertThat(new String(process.getInputStream().readAllBytes())).contains("journal inspection refused");
        }
        var process = new ProcessBuilder("python3", helper.toString(), root.toString(), "drain").redirectErrorStream(true).start();
        assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        assertThat(new String(process.getInputStream().readAllBytes())).contains("DRAINED");
    }
}
