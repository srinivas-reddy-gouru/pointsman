package dev.pointsman.gateway.tenancy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/**
 * The live-file bound of the epoch ring over MANY cycles, not one reuse (AQ56 file/retention, J2/J4/J7 of the
 * release-candidate acceptance matrix): the journal never holds more than R slot directories, every name stays inside
 * s00..s{R-1}, retired slots are reused, age alone rotates an epoch, and a restart over a populated ring drains it.
 * This bounds the journal's live directories and files only; kernel dentry/slab memory is not bounded here
 * (JournalEpochStore's header) and belongs to the endurance campaign.
 */
class JournalEpochRingBoundTest {
    @TempDir Path root;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private JournalEpochStore open(int identities, int retained, long ageMs, int capacity) throws IOException {
        return new JournalEpochStore(root, new JournalEpochStore.Options(identities, retained, ageMs, 2000, 268435456, 10),
                capacity, meters);
    }
    private static void save(JournalEpochStore.Lease lease, String name) throws IOException {
        Path p = lease.directory().resolve(name); Files.writeString(p, name); lease.present(name, p);
    }
    /** Every directory below the journal root: slots only (the q/ quarantine directory is never created here). */
    private List<String> slotNames() throws IOException {
        try (var children = Files.list(root)) {
            return children.filter(Files::isDirectory).map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
    private double counter(String name) {
        var c = meters.find(name).counter(); return c == null ? 0 : c.count();
    }

    @Test void repeatedChurnNeverExceedsTheRingAndReusesRetiredSlots() throws Exception {
        int retained = 3;
        Set<String> seen = new TreeSet<>();
        try (var s = open(2, retained, 60_000, 4)) {
            for (int i = 0; i < 200; i++) {
                String id = "id" + i;
                try (var lease = s.acquire(id, id, true)) { save(lease, id + ".intent"); }
                try (var lease = s.acquire(id, id, false)) { save(lease, id + ".json"); lease.delete(id + ".intent"); }
                try (var lease = s.acquire(id, id, false)) { lease.delete(id + ".json"); }
                s.maintain();
                List<String> dirs = slotNames();
                assertThat(dirs).as("cycle %d", i).hasSizeLessThanOrEqualTo(retained)
                        .allMatch(n -> n.matches("s0[0-2]"), "inside s00..s02");
                seen.addAll(dirs);
                assertThat(s.pending()).as("cycle %d", i).isZero();
            }
            // 200 identities at 2 per epoch is 100 epochs through a ring of 3: retirement and reuse, not growth.
            assertThat(seen).isSubsetOf("s00", "s01", "s02");
            assertThat(counter("gateway.usage.journal.epoch_removals")).isGreaterThanOrEqualTo(90);
            assertThat(counter("gateway.usage.journal.admission_refused")).isZero();
            assertThat(s.identityCount()).isZero();
        }
    }

    @Test void ageAloneRotatesAnEpochOnceAnotherSlotIsReady() throws Exception {
        try (var s = open(100, 3, 1, 10)) {
            Path first;
            try (var a = s.acquire("a", "a", true)) { save(a, "a.intent"); first = a.directory(); }
            Path second = first;
            // At most 50 more identities against a per-epoch limit of 100: rotation by COUNT is impossible here, so a
            // different directory proves rotation by AGE (the first mutation run of this test let count rotation pass).
            for (int i = 0; second.equals(first) && i < 50; i++) {
                s.maintain();                       // prepares the next slot; the open epoch is already older than 1 ms
                Thread.sleep(20);                   // bounded wait for the maintenance thread's mkdir + fsync
                String id = "b" + i;
                try (var b = s.acquire(id, id, true)) { second = b.directory(); }
            }
            assertThat(second).isNotEqualTo(first);
            assertThat(second.getFileName().toString()).matches("s0[0-2]");
            assertThat(slotNames()).hasSizeLessThanOrEqualTo(3);
        }
    }

    @Test void restartOverAPopulatedRingAdoptsEveryRecordAndThenRetiresTheSlots() throws Exception {
        Map<String, Path> written = new TreeMap<>();
        try (var s = open(1, 3, 60_000, 10)) {
            for (String id : List.of("a", "b", "c")) {
                try (var lease = s.acquire(id, id, true)) { save(lease, id + ".intent"); written.put(id, lease.directory()); }
            }
            assertThatThrownBy(() -> s.acquire("d", "d", true)).hasMessageContaining("ring_exhausted");
        }
        assertThat(new TreeSet<>(written.values())).hasSize(3);       // one identity per epoch: the ring is full
        try (var s = open(1, 3, 60_000, 10)) {
            assertThat(s.pendingIdentities()).containsExactlyInAnyOrder("a", "b", "c");
            List<JournalEpochStore.Ref> refs = s.records();
            assertThat(refs).hasSize(3);
            for (var ref : refs) {
                try (var lease = s.acquire(ref)) {
                    assertThat(lease).isNotNull();
                    String name = ref.path().getFileName().toString();
                    assertThat(Files.readString(ref.path())).isEqualTo(name);   // byte-for-byte what was written
                    lease.delete(name);
                }
            }
            assertThat(s.pending()).isZero();
            s.maintain();
            // Every slot of the old incarnation closed on restart and has now been retired; at most the freshly
            // prepared next slot remains, and a new identity is admitted again.
            assertThat(slotNames()).hasSizeLessThanOrEqualTo(1);
            try (var lease = s.acquire("e", "e", true)) { assertThat(lease.directory().getFileName().toString()).matches("s0[0-2]"); }
        }
    }
}
