package dev.pointsman.gateway;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-MIGRATION-IMMUTABLE: an applied migration's bytes never change.
 *
 * <p>The defect this makes impossible, which is not hypothetical. A documentation restructure
 * rewrote a {@code docs/} path inside a COMMENT in eight already-applied migrations. Flyway stores
 * each migration's checksum in {@code flyway_schema_history} and refuses to start when the file no
 * longer matches it, so the next rebuild of the running stack died with "Migration checksum
 * mismatch for migration version 8" and would not boot.
 *
 * <p><b>Why the estate could not see it.</b> Every migration test starts a fresh Postgres through
 * Testcontainers, applies all 44 migrations from scratch, and compares each checksum against the
 * row it just wrote. A fresh database never disagrees with the files that built it. The failure
 * only exists where a database already carries history, which is every real deployment and no
 * test. That asymmetry is why this pin is a file comparison rather than a database one - it has to
 * catch the edit, not the mismatch.
 *
 * <p><b>What to do when this fails.</b> If you meant to change what a migration DOES, add a new
 * migration; the old one has already run everywhere and cannot be un-run. If you meant to change a
 * comment, do not - an applied migration is a historical record, and a stale documentation path
 * inside one is correct rather than untidy. If you ADDED a migration, add its line to
 * {@code migration-checksums.txt}; that is the only legitimate edit to that file.
 */
class MigrationImmutabilityTest {

    private static final Path MIGRATIONS = Path.of("src", "main", "resources", "db", "migration");
    private static final Path LOCK = Path.of("src", "test", "resources", "migration-checksums.txt");

    @Test
    @DisplayName("M-MIGRATION-IMMUTABLE: no applied migration's bytes have changed")
    void migrationsAreImmutable() throws Exception {
        Map<String, String> locked = new LinkedHashMap<>();
        for (String line : Files.readAllLines(LOCK)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.trim().split("\\s+");
            locked.put(parts[0], parts[1]);
        }
        assertThat(locked).as("the lock file must actually list migrations").isNotEmpty();

        Map<String, String> onDisk = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(MIGRATIONS)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".sql")).sorted().toList()) {
                onDisk.put(p.getFileName().toString(), sha256(p));
            }
        }

        List<String> changed = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (var e : locked.entrySet()) {
            String actual = onDisk.get(e.getKey());
            if (actual == null) {
                missing.add(e.getKey());
            } else if (!actual.equals(e.getValue())) {
                changed.add(e.getKey());
            }
        }
        List<String> unlocked = onDisk.keySet().stream().filter(k -> !locked.containsKey(k)).toList();

        assertThat(changed).as(
                "these migrations have already been applied to real databases and their bytes "
                + "changed. Flyway will refuse to start against any database carrying their old "
                + "checksum. To change behaviour, add a new migration; to change a comment, do not - "
                + "an applied migration is a historical record").isEmpty();
        assertThat(missing).as(
                "these migrations are in the lock but gone from disk. Deleting an applied migration "
                + "breaks every existing deployment the same way editing one does").isEmpty();
        assertThat(unlocked).as(
                "new migrations must be added to migration-checksums.txt, which is what makes the "
                + "next edit to them fail this test").isEmpty();
    }

    private static String sha256(Path p) throws IOException, java.security.NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p));
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
