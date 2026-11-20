package dev.pointsman.gateway.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * v1 qualification gate 4 (Q04.12): the journal must not fall back to storage that disappears with the container. The
 * mountinfo lines are real shapes: a container's overlay root, a named volume, a tmpfs, a host bind mount.
 */
class JournalVolumeCheckTest {

    private static final String ROOT = "1466 1397 0:318 / / rw,relatime master:612 - overlay overlay rw,lowerdir=/x";
    private static final String PROC = "1467 1466 0:321 / /proc rw,nosuid,nodev,noexec,relatime - proc proc rw";
    private static final String VOLUME = "1502 1466 259:1 /var/lib/docker/volumes/v1_usage_journal/_data /data/usage"
            + " rw,relatime master:1 - ext4 /dev/nvme0n1p1 rw";
    private static final String TMPFS = "1503 1466 0:330 / /data/usage rw,nosuid,nodev - tmpfs tmpfs rw,size=65536k";
    private static final String DATA = "1504 1466 259:1 /srv/data /data rw,relatime - xfs /dev/sdb1 rw";
    private static final String SPACED = "1505 1466 259:1 /srv/j /data/usage\\040journal rw - ext4 /dev/sdc1 rw";

    private static Path mountinfo(Path dir, String... lines) throws Exception {
        Path file = dir.resolve("mountinfo");
        Files.write(file, List.of(lines));
        return file;
    }

    @Test
    void aJournalOnTheContainersRootFilesystemRefusesToStart(@TempDir Path tmp) throws Exception {
        Path info = mountinfo(tmp, ROOT, PROC);
        assertThatThrownBy(() -> new JournalVolumeCheck("/data/usage", true, info))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/data/usage is not on a persistent volume")
                .hasMessageContaining("Mount a persistent volume at /data/usage");
    }

    @Test
    void aJournalOnItsOwnPersistentVolumeStarts(@TempDir Path tmp) throws Exception {
        Path info = mountinfo(tmp, ROOT, PROC, VOLUME);
        assertThatCode(() -> new JournalVolumeCheck("/data/usage", true, info)).doesNotThrowAnyException();
        assertThat(JournalVolumeCheck.mountOf(Path.of("/data/usage"), List.of(ROOT, PROC, VOLUME)))
                .isEqualTo(new JournalVolumeCheck.Mount("/data/usage", "ext4"));
    }

    @Test
    void aMemoryBackedMountIsStillEphemeral(@TempDir Path tmp) throws Exception {
        Path info = mountinfo(tmp, ROOT, TMPFS);
        assertThatThrownBy(() -> new JournalVolumeCheck("/data/usage", true, info))
                .hasMessageContaining("filesystem tmpfs");
    }

    @Test
    void theDeepestMountHoldingTheDirectoryIsTheOneJudged(@TempDir Path tmp) throws Exception {
        Path info = mountinfo(tmp, ROOT, DATA);
        assertThatCode(() -> new JournalVolumeCheck("/data/usage/replica-a", true, info)).doesNotThrowAnyException();
        assertThat(JournalVolumeCheck.mountOf(Path.of("/data/usage/replica-a"), List.of(ROOT, DATA)).point()).isEqualTo("/data");
        assertThat(JournalVolumeCheck.mountOf(Path.of("/data/usage journal"), List.of(ROOT, SPACED)).point())
                .as("mountinfo's octal escapes are decoded").isEqualTo("/data/usage journal");
    }

    @Test
    void anUnreadableMountTableRefusesRatherThanAssumes(@TempDir Path tmp) {
        assertThatThrownBy(() -> new JournalVolumeCheck("/data/usage", true, tmp.resolve("absent")))
                .hasMessageContaining("cannot be verified");
        assertThatThrownBy(() -> new JournalVolumeCheck("", true, tmp.resolve("absent")))
                .hasMessageContaining("no journal directory is configured");
    }

    @Test
    void offByDefaultNothingIsRequired(@TempDir Path tmp) throws Exception {
        Path info = mountinfo(tmp, ROOT);
        assertThatCode(() -> new JournalVolumeCheck("/data/usage", false, info)).doesNotThrowAnyException();
        assertThatCode(() -> new JournalVolumeCheck("", false, tmp.resolve("absent"))).doesNotThrowAnyException();
    }
}
