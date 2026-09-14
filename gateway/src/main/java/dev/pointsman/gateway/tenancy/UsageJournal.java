package dev.pointsman.gateway.tenancy;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.pointsman.gateway.identity.IdentityBundle;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Per-instance durable delivery journal. Contains usage metadata, never prompts or credentials.
 * A persistent local volume and a filesystem supporting atomic rename/fsync are required.
 * Unmatched dispatch intents recover as UNKNOWN, requiring provider reconciliation, never as free usage.
 */
@Component
public class UsageJournal {
    private final UsageEventRepository repository;
    private final MeterRegistry meters;
    private final Path directory;
    private final int maxEntries;
    private final int replayBatchSize;
    private final ObjectMapper mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build()
            .setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
            .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY);
    private FileChannel lockChannel;
    private FileLock lock;

    public UsageJournal(UsageEventRepository repository, MeterRegistry meters, String directory, int maxEntries) throws IOException {
        this(repository, meters, directory, maxEntries, 100, 1000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public UsageJournal(UsageEventRepository repository, MeterRegistry meters,
                        @Value("${pointsman.usage.journal-directory:}") String directory,
                        @Value("${pointsman.usage.journal-max-entries:10000}") int maxEntries,
                        @Value("${pointsman.usage.journal-replay-batch-size:100}") int replayBatchSize,
                        @Value("${pointsman.usage.journal-replay-interval-ms:1000}") long replayIntervalMs) throws IOException {
        if (replayBatchSize < 1 || replayIntervalMs < 1)
            throw new IllegalArgumentException("pointsman.usage.journal-replay-batch-size and journal-replay-interval-ms must be positive");
        this.replayBatchSize = replayBatchSize;
        this.repository = repository;
        this.meters = meters;
        if (maxEntries < 1) throw new IllegalArgumentException("journal max entries must be positive");
        this.maxEntries = maxEntries;
        this.directory = directory.isBlank() ? null : Path.of(directory).toAbsolutePath();
        if (this.directory != null) {
            Files.createDirectories(this.directory);
            lockChannel = FileChannel.open(this.directory.resolve("journal.lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE);
            try {
                lock = lockChannel.tryLock();
                if (lock == null) throw new IOException("usage journal is already owned by another process");
            } catch (IOException | RuntimeException failure) {
                lockChannel.close();
                throw failure;
            }
            // No active requests exist at boot: every unmatched intent is an interrupted attempt.
            try (var paths = Files.list(this.directory)) {
                for (Path intent : paths.filter(p -> p.toString().endsWith(".intent")).toList()) {
                    Path settled = Path.of(intent.toString().replaceFirst("\\.intent$", ".json"));
                    if (Files.exists(settled)) Files.delete(intent);
                    else Files.move(intent, settled, StandardCopyOption.ATOMIC_MOVE);
                }
            }
            forceDirectory();
            meters.gauge("gateway.usage.journal.pending", this, UsageJournal::pending);
        }
    }

    public boolean enabled() { return directory != null; }

    public synchronized UUID begin(IdentityBundle bundle, String model, String provider, UUID credential) {
        UUID attempt = UUID.randomUUID();
        if (!enabled()) return attempt;
        if (bundle == null) throw new IllegalStateException("durable dispatch requires an identity bundle");
        UsageEvent intent = new UsageEvent(bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(),
                model, provider, 0, 0, 0, BigDecimal.ZERO, false, null,
                503, "accounting_interrupted", null, credential, "UPSTREAM", attempt, "UNKNOWN");
        intent.journalIdentity(attempt);
        write(intent, ".intent", null);
        return attempt;
    }

    /** Synchronous fsync before returning to the caller. Delivery to Postgres is asynchronous. */
    public synchronized void append(UsageEvent event) {
        if (!enabled()) throw new IllegalStateException("journal disabled");
        // V52: a row carrying its client request identity is journaled UNDER that identity, so one client
        // request is one event_id whatever its origin. An UPSTREAM row still settles its attempt's intent,
        // which lives under the attempt id: left behind, boot recovery would turn it into a second row.
        // A COALESCED row carries its LEADER's attempt id and must never settle the leader's intent.
        UUID settlesAttemptIntent = null;
        if (event.getRequestId() != null) {
            event.journalIdentity(event.getRequestId());
            if ("UPSTREAM".equals(event.getOrigin())) settlesAttemptIntent = event.getAttemptId();
        } else if ("UPSTREAM".equals(event.getOrigin()) && event.getAttemptId() != null) {
            event.journalIdentity(event.getAttemptId());
        }
        write(event, ".json", settlesAttemptIntent);
        try {
            Files.deleteIfExists(directory.resolve(event.getEventId() + ".intent"));
            if (settlesAttemptIntent != null) Files.deleteIfExists(directory.resolve(settlesAttemptIntent + ".intent"));
            forceDirectory();
        } catch (IOException failure) { throw unavailable(failure); }
    }

    /** Mark a failed dispatch as uncertain. An error response is not proof of zero provider spend. */
    public synchronized void uncertain(UUID attempt) {
        if (!enabled() || attempt == null) return;
        Path intent = directory.resolve(attempt + ".intent");
        try {
            if (Files.exists(intent)) {
                Files.move(intent, directory.resolve(attempt + ".json"), StandardCopyOption.ATOMIC_MOVE);
                forceDirectory();
            }
        } catch (IOException failure) { throw unavailable(failure); }
    }

    /** {@code settlesIntent}: an attempt intent this write replaces. A full journal refuses NEW entries,
     *  never the settlement of one it already holds - the provider has been dispatched by then. */
    private void write(UsageEvent event, String suffix, UUID settlesIntent) {
        Path destination = directory.resolve(event.getEventId() + suffix);
        Path temporary = directory.resolve(event.getEventId() + ".tmp");
        try {
            boolean existing = Files.exists(directory.resolve(event.getEventId() + ".intent"))
                    || Files.exists(directory.resolve(event.getEventId() + ".json"))
                    || (settlesIntent != null && Files.exists(directory.resolve(settlesIntent + ".intent")));
            if (!existing && pending() >= maxEntries) throw new IOException("usage journal capacity exhausted");
            byte[] bytes = mapper.writeValueAsBytes(event);
            try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) file.write(buffer);
                file.force(true);
            }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory();
        } catch (IOException failure) { throw unavailable(failure); }
    }

    private RuntimeException unavailable(Exception failure) {
        meters.counter("gateway.usage.journal.failures").increment();
        return new JournalUnavailableException(failure);
    }

    private void forceDirectory() throws IOException {
        try (FileChannel dir = FileChannel.open(directory, StandardOpenOption.READ)) { dir.force(true); }
    }

    public synchronized long pending() {
        if (!enabled()) return 0;
        try (var paths = Files.list(directory)) {
            return paths.filter(p -> p.toString().endsWith(".json") || p.toString().endsWith(".intent")).count();
        } catch (IOException e) { return maxEntries; }
    }

    @Scheduled(fixedDelayString = "${pointsman.usage.journal-replay-interval-ms:1000}",
            initialDelayString = "${pointsman.usage.journal-replay-interval-ms:1000}")
    public void replay() {
        if (!enabled()) return;
        try (var paths = Files.list(directory)) {
            for (Path path : paths.filter(p -> p.toString().endsWith(".json")).limit(replayBatchSize).toList()) {
                UsageEvent event = mapper.readValue(Files.readAllBytes(path), UsageEvent.class);
                if (!repository.existsByEventId(event.getEventId())) repository.saveAndFlush(event);
                Files.delete(path);
                forceDirectory();
                meters.counter("gateway.usage.journal.delivered").increment();
            }
        } catch (Exception failure) {
            // Keep the file, including on an uncertain database acknowledgement. event_id makes replay idempotent.
            meters.counter("gateway.usage.journal.replay_failures").increment();
        }
    }

    @PreDestroy
    public synchronized void close() throws IOException {
        if (lock != null) lock.release();
        if (lockChannel != null) lockChannel.close();
    }

    public static final class JournalUnavailableException extends dev.pointsman.gateway.exception.GatewayException {
        public JournalUnavailableException(Exception cause) {
            super("Durable usage accounting is unavailable; retry after journal recovery", null, null,
                    503, "service_unavailable", dev.pointsman.gateway.exception.ErrorCodes.ACCOUNTING_UNAVAILABLE, cause);
        }
        @Override public boolean isRetryable() { return false; }
    }
}
