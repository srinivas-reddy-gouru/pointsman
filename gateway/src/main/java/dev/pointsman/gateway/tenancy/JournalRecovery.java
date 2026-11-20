package dev.pointsman.gateway.tenancy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Recovery plans the complete namespace before making any precedence decision destructive.
 * Conflicting settlements remain byte-for-byte in place and refuse startup. No obligation is released.
 * A newer reader is required until every epoch/quarantine obligation has been reconciled. */
final class JournalRecovery {
    private JournalRecovery() { }
    static void recover(Path root, ObjectMapper mapper) throws IOException {
        List<Path> dirs = JournalEpochStore.directories(root);
        Map<String, List<Path>> groups = new TreeMap<>();
        List<Path> temporary = new ArrayList<>();
        for (Path dir : dirs) try (var files = Files.list(dir)) {
            for (Path p : files.toList()) {
                if (Files.isSymbolicLink(p)) throw new IOException("Symlink in journal: " + p);
                String name = p.getFileName().toString();
                if (JournalEpochStore.isRecord(name)) {
                    if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Nonregular journal record " + p);
                    String key = name.replaceFirst("\\.(intent|reservation)$", ".json");
                    groups.computeIfAbsent(key, k -> new ArrayList<>()).add(p);
                } else if (name.endsWith(".tmp")) {
                    if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Nonregular temporary record " + p);
                    temporary.add(p);
                } else if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
                        && !name.equals("journal.lock") && !name.endsWith(".unreadable")) {
                    throw new IOException("Unknown journal evidence requires operator reconciliation: " + p);
                }
            }
        }
        List<Path> discard = new ArrayList<>(), convert = new ArrayList<>(), winners = new ArrayList<>();
        Map<String, Path> identityDirectory = new HashMap<>();
        for (var entry : groups.entrySet()) {
            List<Path> paths = entry.getValue();
            List<Path> settled = paths.stream().filter(p -> !p.toString().endsWith(".intent")).toList();
            Path winner;
            if (!settled.isEmpty()) {
                winner = settled.getFirst();
                if (paths.size() > 1) {
                    validate(winner, mapper); // never delete a good intent on filename evidence alone
                    byte[] bytes = Files.readAllBytes(winner);
                    for (Path p : settled) {
                        validate(p, mapper);
                        if (!p.getFileName().equals(winner.getFileName()) || !Arrays.equals(bytes, Files.readAllBytes(p)))
                            throw conflict(entry.getKey());
                    }
                }
            } else {
                winner = paths.getFirst();
                if (paths.size() > 1) {
                    byte[] bytes = Files.readAllBytes(winner);
                    for (Path p : paths) if (!Arrays.equals(bytes, Files.readAllBytes(p))) throw conflict(entry.getKey());
                }
                convert.add(winner);
            }
            String id = JournalEpochStore.identity(entry.getKey());
            Path previous = identityDirectory.putIfAbsent(id, winner.getParent());
            if (previous != null && !previous.equals(winner.getParent())) throw conflict("split identity " + id);
            winners.add(winner);
            for (Path p : paths) if (!p.equals(winner)) discard.add(p);
        }
        // Above this line there have been NO mutations: any conflict preserves every original.
        for (Path p : winners) {
            try (FileChannel file = FileChannel.open(p, StandardOpenOption.READ)) { file.force(true); }
            JournalEpochStore.force(p.getParent());
        }
        for (Path p : discard) { Files.delete(p); JournalEpochStore.force(p.getParent()); }
        for (Path p : convert) {
            Path target = p.resolveSibling(p.getFileName().toString().replaceFirst("\\.intent$", ".json"));
            Files.move(p, target, StandardCopyOption.ATOMIC_MOVE);
            JournalEpochStore.force(p.getParent());
        }
        for (Path p : temporary) { Files.delete(p); JournalEpochStore.force(p.getParent()); }
    }
    private static IOException conflict(String key) {
        return new IOException("Conflicting journal records require operator reconciliation before startup: " + key);
    }
    private static void validate(Path path, ObjectMapper mapper) throws IOException {
        String name = path.getFileName().toString();
        try {
            if (name.endsWith(".dispatch.json")) {
                ProviderDispatch d = mapper.readValue(Files.readAllBytes(path), ProviderDispatch.class);
                if (!(d.getRequestId() + "." + d.getDispatchId() + ".dispatch.json").equals(name)) throw conflict(name);
            } else {
                UsageEvent e = mapper.readValue(Files.readAllBytes(path), UsageEvent.class);
                String expected = e.getEventId() + (name.endsWith(".reservation") ? ".reservation" : ".json");
                if (!expected.equals(name)) throw conflict(name);
            }
        } catch (RuntimeException e) { throw new IOException("Invalid competing journal record " + name, e); }
    }
}
