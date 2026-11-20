package dev.pointsman.gateway.tenancy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Refuses to start when the usage journal would live on storage that disappears with the process's container
 * (v1 qualification gate 4, Q04.12 "missing mount: no fallback to ephemeral persistence").
 *
 * <p>The image creates {@code /data/usage} itself and the journal creates its directory if absent, so a deployment that
 * forgot the volume started normally and journaled into the container's writable layer: settlements held there while
 * PostgreSQL was down would be lost with the container, silently. With
 * {@code pointsman.usage.journal-require-volume=true} (the v1 overlay sets it) the journal directory must sit on a
 * mount of its own - not the root filesystem - whose filesystem is not memory-backed ({@code tmpfs}, {@code ramfs}) or
 * a container overlay. The mount is read from {@code /proc/self/mountinfo}; when that cannot be read the requirement
 * cannot be verified and the gateway refuses, rather than assume.
 *
 * <p>Off by default: host-process harnesses and single-host installs legitimately journal on the host's own disk.
 */
@Component
public class JournalVolumeCheck {

    private static final Logger log = LoggerFactory.getLogger(JournalVolumeCheck.class);
    static final Path MOUNTINFO = Path.of("/proc/self/mountinfo");
    private static final Set<String> EPHEMERAL_TYPES = Set.of("tmpfs", "ramfs", "overlay", "aufs");

    @org.springframework.beans.factory.annotation.Autowired
    public JournalVolumeCheck(@Value("${pointsman.usage.journal-directory:}") String directory,
                              @Value("${pointsman.usage.journal-require-volume:false}") boolean required) {
        this(directory, required, MOUNTINFO);
    }

    JournalVolumeCheck(String directory, boolean required, Path mountinfo) {
        if (!required) return;
        if (directory == null || directory.isBlank()) {
            throw new IllegalStateException("pointsman.usage.journal-require-volume is true but no journal directory is"
                    + " configured (pointsman.usage.journal-directory)");
        }
        Path dir = Path.of(directory).toAbsolutePath().normalize();
        List<String> lines;
        try {
            lines = Files.readAllLines(mountinfo);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("pointsman.usage.journal-require-volume is true but " + mountinfo
                    + " cannot be read, so the journal's volume cannot be verified: " + e.getMessage(), e);
        }
        Mount mount = mountOf(dir, lines);
        if (mount == null || mount.point().equals("/") || EPHEMERAL_TYPES.contains(mount.type())) {
            throw new IllegalStateException("The usage journal directory " + dir + " is not on a persistent volume of its"
                    + " own (it is on " + (mount == null ? "an unknown mount" : "'" + mount.point() + "', filesystem "
                    + mount.type()) + "). Journal records held while the database is unreachable would be lost with"
                    + " the container. Mount a persistent volume at " + dir + " (pointsman.usage.journal-require-volume"
                    + " is true).");
        }
        log.info("Usage journal volume verified: {} is on mount {} ({})", dir, mount.point(), mount.type());
    }

    record Mount(String point, String type) { }

    /** The mount holding {@code dir}: the longest mount point that is a prefix of it, with its filesystem type. */
    static Mount mountOf(Path dir, List<String> mountinfo) {
        Mount best = null;
        int bestDepth = -1;
        for (String line : mountinfo) {
            String[] f = line.split(" ");
            int separator = java.util.Arrays.asList(f).indexOf("-");
            if (f.length < 5 || separator < 0 || separator + 1 >= f.length) continue;
            Path point = Path.of(unescape(f[4]));
            if (dir.startsWith(point) && point.getNameCount() >= bestDepth) {
                // Equal depth: the later line wins, as the later mount shadows the earlier at the same point.
                best = new Mount(point.toString(), f[separator + 1]);
                bestDepth = point.getNameCount();
            }
        }
        return best;
    }

    /** mountinfo escapes space, tab, newline and backslash as three-digit octal. */
    private static String unescape(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 3 < s.length() && Character.isDigit(s.charAt(i + 1))) {
                out.append((char) Integer.parseInt(s.substring(i + 1, i + 4), 8));
                i += 3;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
