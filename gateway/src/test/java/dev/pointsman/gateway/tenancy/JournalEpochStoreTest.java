package dev.pointsman.gateway.tenancy;

import com.fasterxml.jackson.databind.json.JsonMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

/** Deterministic barriers cover publication, cleanup and late creation, rather than sleep-only races. */
class JournalEpochStoreTest {
    @TempDir Path root;
    private JournalEpochStore open(int identities, int retained, long wait) throws IOException {
        return new JournalEpochStore(root, new JournalEpochStore.Options(identities, retained,
                60_000, wait, 268435456, 10), 100, new SimpleMeterRegistry());
    }
    private void save(JournalEpochStore.Lease lease, String name, String value) throws IOException {
        Path p = lease.directory().resolve(name); Files.writeString(p, value); lease.present(name, p);
    }
    @Test void absentDeleteDoesNoFilesystemUnlink() throws Exception {
        try (var s = open(2, 2, 2000); var lease = s.acquire("a", "a", true)) {
            AtomicInteger calls = new AtomicInteger();
            s.gate = (point, path) -> { if (point.equals("beforeUnlink")) calls.incrementAndGet(); };
            lease.delete("a.intent"); assertThat(calls.get()).isZero();
        }
    }
    @Test void failedReplacementKeepsPriorPresentRecord() throws Exception {
        try (var s = open(2, 2, 2000)) {
            Path old;
            try (var lease = s.acquire("a", "a", true)) { save(lease, "a.json", "old"); old = lease.present("a.json"); }
            try (var lease = s.acquire("a", "a", true)) {
                Files.writeString(lease.directory().resolve("a.tmp"), "replacement");
                // Failure before atomic rename must not release the existing PRESENT entry.
                assertThat(lease.present("a.json")).isEqualTo(old);
            }
            assertThat(s.pending()).isEqualTo(1);
            assertThat(Files.readString(old)).isEqualTo("old");
        }
    }
    @Test void replaySkipsWritingIdentityWhileOtherIdentityProgresses() throws Exception {
        try (var s = open(4, 2, 2000); var pool = Executors.newSingleThreadExecutor()) {
            CountDownLatch published = new CountDownLatch(1), release = new CountDownLatch(1);
            Future<?> writer = pool.submit(() -> {
                try (var lease = s.acquire("a", "a", true)) {
                    save(lease, "a.json", "value"); published.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("barrier timed out");
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            try {
                assertThat(published.await(5, TimeUnit.SECONDS)).isTrue();
                var ref = s.records().getFirst();
                assertThat(s.acquire(ref)).isNull();
                try (var unrelated = s.acquire("b", "b", true)) { save(unrelated, "b.json", "other"); }
                assertThat(s.pending()).isEqualTo(2);
            } finally { release.countDown(); writer.get(5, TimeUnit.SECONDS); }
        }
    }
    @Test void ringExhaustionRefusesNewIdentityButAllowsSettlementOfExisting() throws Exception {
        try (var s = open(1, 2, 2000)) {
            try (var a = s.acquire("a", "a", true)) { save(a, "a.intent", "intent"); }
            try (var b = s.acquire("b", "b", true)) { save(b, "b.intent", "intent"); }
            assertThatThrownBy(() -> s.acquire("c", "c", true)).isInstanceOf(IOException.class).hasMessageContaining("ring_exhausted");
            try (var a = s.acquire("a", "a", true)) { save(a, "a.json", "settled"); a.delete("a.intent"); }
            assertThat(s.pending()).isEqualTo(2);
        }
    }
    @Test void staleSnapshotCannotAccessReusedDirectoryIncarnation() throws Exception {
        try (var s = open(1, 2, 2000)) {
            try (var a = s.acquire("a", "a", true)) { save(a, "a.json", "a"); }
            var old = s.records().getFirst();
            try (var b = s.acquire("b", "b", true)) { save(b, "b.json", "b"); }
            try (var a = s.acquire("a", "a", false)) { a.delete("a.json"); }
            s.maintain();
            try (var c = s.acquire("c", "c", true)) { save(c, "c.json", "c"); }
            assertThat(s.acquire(old)).isNull();
            assertThat(s.pending()).isEqualTo(2);
        }
    }
    @Test void timedOutCreationRetainsSingleWorkerUntilLateCompletion() throws Exception {
        try (var s = open(2, 2, 40)) {
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            AtomicInteger starts = new AtomicInteger();
            s.gate = (point, path) -> {
                if (point.equals("beforeRootFsync")) {
                    starts.incrementAndGet(); entered.countDown();
                    try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("barrier timeout"); }
                    catch (InterruptedException e) { throw new IOException(e); }
                }
            };
            try {
                assertThatThrownBy(() -> s.acquire("a", "a", true)).isInstanceOf(IOException.class).hasMessageContaining("timeout");
                assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> s.acquire("b", "b", true)).isInstanceOf(IOException.class).hasMessageContaining("timeout");
                assertThat(starts.get()).isEqualTo(1);
            } finally { release.countDown(); }
        }
    }
    @Test void unlinkFailureRetainsPresentEntryAndDirectory() throws Exception {
        try (var s = open(1, 2, 2000)) {
            try (var a = s.acquire("a", "a", true)) {
                save(a, "a.json", "a");
                s.gate = (point, path) -> { if (point.equals("beforeUnlink")) throw new IOException("injected"); };
                assertThatThrownBy(() -> a.delete("a.json")).isInstanceOf(IOException.class);
                assertThat(a.present("a.json")).exists();
            }
            assertThat(s.pending()).isEqualTo(1);
        }
    }
    @Test void failedQuarantineFsyncRetainsObligationUntilRestart() throws Exception {
        try (var s = open(1, 2, 2000)) {
            try (var a = s.acquire("a", "a", true)) {
                save(a, "a.json", "broken");
                s.gate = (point, path) -> { if (point.equals("afterQuarantineRename")) throw new IOException("injected"); };
                assertThatThrownBy(() -> a.quarantine("a.json")).isInstanceOf(IOException.class);
            }
            assertThatThrownBy(() -> s.acquire("a", "a", false)).isInstanceOf(IOException.class).hasMessageContaining("Uncertain quarantine");
            assertThat(s.pending()).isEqualTo(1);
            assertThat(s.quarantineCount()).isEqualTo(1);
        }
    }
    @Test void malformedCompetingSettlementCannotEraseIntent() throws Exception {
        Path slot = Files.createDirectory(root.resolve("s00"));
        String id = java.util.UUID.randomUUID().toString();
        Path intent = root.resolve(id + ".intent"), settled = slot.resolve(id + ".json");
        Files.writeString(intent, "original intent"); Files.writeString(settled, "broken");
        assertThatThrownBy(() -> JournalRecovery.recover(root, new JsonMapper())).isInstanceOf(IOException.class);
        assertThat(Files.readString(intent)).isEqualTo("original intent");
        assertThat(Files.readString(settled)).isEqualTo("broken");
    }
    @Test void splitIdentityRefusesBootBeforeAnyMutation() throws Exception {
        Path slot = Files.createDirectory(root.resolve("s00"));
        Files.writeString(root.resolve("a.json"), "a");
        Files.writeString(slot.resolve("a.d.dispatch.json"), "dispatch");
        Files.writeString(root.resolve("a.tmp"), "temporary evidence");
        assertThatThrownBy(() -> JournalRecovery.recover(root, new JsonMapper())).isInstanceOf(IOException.class).hasMessageContaining("split identity");
        assertThat(root.resolve("a.tmp")).exists(); assertThat(slot.resolve("a.d.dispatch.json")).exists();
    }
    @Test void legacyFlatIntentRecoversAndNewIdentitiesUseEpochs() throws Exception {
        Files.writeString(root.resolve("a.intent"), "old-format intent");
        JournalRecovery.recover(root, new JsonMapper());
        try (var s = open(1, 2, 2000)) {
            assertThat(root.resolve("a.json")).exists();
            try (var b = s.acquire("b", "b", true)) { assertThat(b.directory()).isNotEqualTo(root); }
        }
    }
    @Test void unrecognisedDirectoryRefusesBoot() throws Exception {
        Files.createDirectory(root.resolve("lost-records"));
        assertThatThrownBy(() -> open(1, 2, 2000)).isInstanceOf(IOException.class).hasMessageContaining("Unknown");
    }
    @Test void budgetArithmeticRejectsUnboundedConfiguration() {
        assertThatThrownBy(() -> new JournalEpochStore.Options(1024, 32, 60000, 250, 1, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("footprint");
        assertThatThrownBy(() -> new JournalEpochStore.Options(1, 257, 60000, 250, 10000000, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void volumeUsableBytesGaugeReportsTheJournalFilesystemAndIsRegistered() throws Exception {
        SimpleMeterRegistry m = new SimpleMeterRegistry();
        try (var s = new JournalEpochStore(root, new JournalEpochStore.Options(2, 2, 60_000, 2000, 268435456, 10), 100, m)) {
            assertThat(s.volumeUsableBytes()).isPositive().isLessThanOrEqualTo(Files.getFileStore(root).getTotalSpace());
            assertThat(m.get("gateway.usage.journal.volume_usable_bytes").gauge().value()).isPositive();
        }
    }
}
