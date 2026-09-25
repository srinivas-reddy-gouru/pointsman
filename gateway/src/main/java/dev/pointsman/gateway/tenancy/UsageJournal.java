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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/** Per-instance durable delivery journal. Contains usage metadata, never prompts or credentials.
 * A persistent local volume and a filesystem supporting atomic rename/fsync are required.
 * Unmatched dispatch intents recover as UNKNOWN, requiring provider reconciliation, never as free usage.
 * V52: {@code <request_id>.intent} stands for a client request; {@code <request_id>.<dispatch_id>.dispatch.intent}
 * and {@code .dispatch.json} hold one physical provider send each and replay to {@code provider_dispatches}.
 * Every record file's name begins with the identity it belongs to, so capacity ({@code journal-max-entries}) is
 * the number of distinct identities with any record still pending: a request keeps its slot until its row AND
 * every one of its dispatch records are delivered.
 *
 * <p><b>Concurrency (15 September soak smoke).</b> Every write method used to be {@code synchronized} and to list the
 * whole directory and force the record and the directory inside the monitor, so a gateway journaled one record at a
 * time, and on Java 21 each request waiting for the monitor held a virtual-thread carrier: with the journal on, a
 * replica served about 30 requests per second and requests whose Redis replies had arrived could not resume. Now
 * only the slot index - how many pending record files each identity has - is guarded, by a short lock that does no
 * I/O. A slot is reserved before its record is written and released if the write fails, so concurrent writers never
 * exceed capacity. The write, force, atomic rename and directory force run concurrently and still complete before the
 * method returns. One identity's records are written by the request that owns it, in order; different identities never
 * share a file name.
 */
@Component
public class UsageJournal {
    private final UsageEventRepository repository;
    private final MeterRegistry meters;
    private final Path directory;
    private final int maxEntries;
    private final int replayBatchSize;
    private final long replayIntervalMs;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UsageJournal.class);
    /** One attributable line a minute while replay keeps failing; the count of suppressed failures rides the line. */
    private static final dev.pointsman.gateway.observability.RateLimitedLog REPLAY_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);
    /** Registered at construction: exported at zero before any failure, so "never failed" is distinguishable from
     *  "never exported" (the soak's stability gate refuses an absent counter). */
    private final io.micrometer.core.instrument.Counter delivered;
    private final io.micrometer.core.instrument.Counter failures;
    private final io.micrometer.core.instrument.Counter replayFailures;
    /** Records set aside because they could not be parsed; their usage was not delivered and needs reconciling. */
    private final io.micrometer.core.instrument.Counter unreadable;
    /** Slice S3: settlement records carried over because a replay ran with the manifest off (never dropped). */
    private final io.micrometer.core.instrument.Counter reservationsCarried;
    /** Slice S3: settlements whose reservation rows retention had provably retired (the record has done its work). */
    private final io.micrometer.core.instrument.Counter settlementsRetired;
    /** Slice S3: settlement records HELD because their reservation rows are gone without retention explaining it:
     *  the record is the recovery evidence and stays until resolved. */
    private final io.micrometer.core.instrument.Counter settlementsHeld;
    /** Held records are retried, not on every pass: the next attempt time per event id. */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> heldUntil = new java.util.concurrent.ConcurrentHashMap<>();
    /** The held record's retry backoff; a test seam, one minute in production. */
    volatile long heldRetryMs = 60_000;
    /** The journal's own replay thread (see {@link #startReplay}); null until Spring starts it. */
    private volatile java.util.concurrent.ScheduledExecutorService replayExecutor;
    private final ObjectMapper mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build()
            .setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
            .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY);
    private FileChannel lockChannel;
    private FileLock lock;

    /** Pending record files per identity: exactly the files ending {@code .json} or {@code .intent}, counted by the
     *  name prefix before the first dot. Built from the directory at boot, then kept by every write and delete. */
    private final Map<String, Integer> slots = new HashMap<>();
    private final ReentrantLock slotLock = new ReentrantLock();

    /** Test seam: runs after a record's bytes are written and before they are forced. */
    interface FlushGate { void beforeFlush(String base); }
    private volatile FlushGate flushGate = base -> { };

    void flushGate(FlushGate gate) { this.flushGate = gate; }

    static final String DISPATCH_INTENT = ".dispatch.intent";
    static final String DISPATCH_SETTLED = ".dispatch.json";
    /** Slice S3: a settlement's reservation obligation carried over by a replay that ran with the manifest off. */
    static final String RESERVATION = ".reservation";
    /** A record replay could not parse, set aside intact under a name replay never lists (v1 qualification Q05.08). */
    static final String UNREADABLE = ".unreadable";

    /** Slice S3: the delivery transaction (the reservation manifest), when the manifest is on. Setter-injected: the
     *  manifest bean always exists; whether it delivers is its own flag. */
    private volatile SettlementDelivery delivery;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSettlementDelivery(SettlementDelivery delivery) {
        this.delivery = delivery;
    }

    /** The delivery this journal replays through, or null (tests and the flag off). */
    SettlementDelivery settlementDelivery() {
        return delivery;
    }

    /** V52 dispatch records replay here. Setter-injected so existing constructor callers keep working;
     *  a dispatch file found while this is absent stays on disk and counts as a replay failure. */
    private volatile ProviderDispatchRepository dispatchRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDispatchRepository(ProviderDispatchRepository dispatchRepository) {
        this.dispatchRepository = dispatchRepository;
    }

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
        this.replayIntervalMs = replayIntervalMs;
        this.repository = repository;
        this.meters = meters;
        this.delivered = meters.counter("gateway.usage.journal.delivered");
        this.failures = meters.counter("gateway.usage.journal.failures");
        this.replayFailures = meters.counter("gateway.usage.journal.replay_failures");
        this.unreadable = meters.counter("gateway.usage.journal.unreadable");
        this.reservationsCarried = meters.counter("gateway.usage.journal.reservations_carried");
        this.settlementsRetired = meters.counter("gateway.usage.journal.settlements_retired");
        this.settlementsHeld = meters.counter("gateway.usage.journal.settlements_held");
        meters.gauge("gateway.usage.journal.held", heldUntil, java.util.Map::size);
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
            try (var paths = Files.list(this.directory)) {
                paths.map(p -> p.getFileName().toString()).filter(UsageJournal::isRecord)
                        .forEach(name -> slots.merge(identityOf(name), 1, Integer::sum));
            }
            meters.gauge("gateway.usage.journal.pending", this, UsageJournal::pending);
        }
    }

    public boolean enabled() { return directory != null; }

    public UUID begin(IdentityBundle bundle, String model, String provider, UUID credential) {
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
    public void append(UsageEvent event) {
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
            deleteRecord(directory.resolve(event.getEventId() + ".intent"));
            if (settlesAttemptIntent != null) deleteRecord(directory.resolve(settlesAttemptIntent + ".intent"));
            forceDirectory();
        } catch (IOException failure) { throw unavailable(failure); }
    }

    /** Mark a failed dispatch as uncertain. An error response is not proof of zero provider spend. */
    public void uncertain(UUID attempt) {
        if (!enabled() || attempt == null) return;
        Path intent = directory.resolve(attempt + ".intent");
        try {
            if (Files.exists(intent)) {
                // Same identity, one record file replacing another: the slot count does not move.
                Files.move(intent, directory.resolve(attempt + ".json"), StandardCopyOption.ATOMIC_MOVE);
                forceDirectory();
            }
        } catch (IOException failure) { throw unavailable(failure); }
    }

    /**
     * V52: the client request's own intent, written ONCE, at its first dispatch, under its request id.
     * It stands for the request, not for a send: the request row settles it (append deletes
     * {@code <request_id>.intent}), as does the terminal failure row, and boot recovery turns a leftover
     * one into a single 503 {@code accounting_interrupted} request row. Per-send facts never live here.
     */
    public void beginRequest(IdentityBundle bundle, RequestIdentity identity, String model, String provider) {
        if (!enabled() || identity == null || identity.requestId() == null) return;
        if (bundle == null) throw new IllegalStateException("durable dispatch requires an identity bundle");
        if (Files.exists(directory.resolve(identity.requestId() + ".intent"))) return;
        UsageEvent intent = new UsageEvent(bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(),
                model, provider, 0, 0, 0, BigDecimal.ZERO, false, null,
                503, "accounting_interrupted", null, null, "UPSTREAM", null, "UNKNOWN");
        intent.requestIdentity(identity.requestId(), identity.clientRequestId());
        intent.journalIdentity(identity.requestId());
        write(intent, ".intent", null);
    }

    /** V52: one physical send is about to leave. Written and fsynced BEFORE the send, as UNKNOWN, so a crash
     *  from here on recovers as a send that may have been billed, never as a free one. */
    public void beginDispatch(ProviderDispatch intent) {
        if (!enabled()) return;
        if (intent.getOutcome() != ProviderDispatch.Outcome.UNKNOWN)
            throw new IllegalArgumentException("a dispatch intent is UNKNOWN until its outcome is observed");
        // Capacity bounds client requests: a send rides on its request's slot while any record of that request is
        // pending (its sends are bounded by the ladder and retry depth); a send whose request holds no slot takes one.
        writeRecord(intent.getRequestId().toString(), dispatchBase(intent), DISPATCH_INTENT, intent);
    }

    private static String dispatchBase(ProviderDispatch dispatch) {
        return dispatch.getRequestId() + "." + dispatch.getDispatchId();
    }

    /** V52: the send's outcome is known. Replaces its intent; a full journal never refuses this, because the
     *  provider was already dispatched. */
    public void settleDispatch(ProviderDispatch settled) {
        if (!enabled()) return;
        String base = dispatchBase(settled);
        writeRecord(settled.getRequestId().toString(), base, DISPATCH_SETTLED, settled);
        try {
            deleteRecord(directory.resolve(base + DISPATCH_INTENT));
            forceDirectory();
        } catch (IOException failure) { throw unavailable(failure); }
    }

    /** {@code settlesIntent}: an attempt intent this write replaces. A full journal refuses NEW entries,
     *  never the settlement of one it already holds - the provider has been dispatched by then. */
    private void write(UsageEvent event, String suffix, UUID settlesIntent) {
        String id = event.getEventId().toString();
        // A row settling a legacy attempt intent lives under that attempt's identity until it is replaced.
        String holder = settlesIntent != null && !holdsSlot(id) && holdsSlot(settlesIntent.toString())
                ? settlesIntent.toString() : id;
        writeRecord(holder, id, suffix, event);
    }

    /** One fsynced, atomically renamed record file named {@code <base><suffix>}. {@code identity} is the slot the
     *  record belongs to: capacity refuses only a record whose identity holds no slot yet, so settling or adding
     *  to a request the journal already holds is never refused - the provider has been dispatched by then. */
    private void writeRecord(String identity, String base, String suffix, Object record) {
        Path destination = directory.resolve(base + suffix);
        Path temporary = directory.resolve(base + ".tmp");
        String fileIdentity = identityOf(base);
        try {
            reserve(identity, fileIdentity);
        } catch (IOException refused) {
            throw unavailable(refused);   // nothing was reserved, so nothing is released
        }
        boolean counted = false;
        try {
            byte[] bytes = mapper.writeValueAsBytes(record);
            // The temporary file is truncated on open, so a write an interrupt cut short is simply written again.
            uninterruptibly(() -> {
                try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) file.write(buffer);
                    flushGate.beforeFlush(base);
                    file.force(true);
                }
            });
            boolean fresh = !Files.exists(destination);
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            // The file is in place from here on, even if forcing the directory fails. Replacing an existing record
            // keeps the file count, so that reservation is returned below.
            counted = fresh;
            forceDirectory();
        } catch (IOException failure) {
            throw unavailable(failure);
        } finally {
            if (!counted) release(fileIdentity);
        }
    }

    /** Reserves one record file for {@code fileIdentity}, refusing only when {@code identity} holds no slot and every
     *  slot is taken. The check and the reservation are one step, so concurrent writers cannot both take the last slot.
     *  Throws with nothing reserved. */
    private void reserve(String identity, String fileIdentity) throws IOException {
        slotLock.lock();
        try {
            if (!slots.containsKey(identity) && slots.size() >= maxEntries)
                throw new IOException("usage journal capacity exhausted");
            slots.merge(fileIdentity, 1, Integer::sum);
        } finally {
            slotLock.unlock();
        }
    }

    private void release(String fileIdentity) {
        slotLock.lock();
        try {
            slots.computeIfPresent(fileIdentity, (key, count) -> count == 1 ? null : count - 1);
        } finally {
            slotLock.unlock();
        }
    }

    private boolean holdsSlot(String identity) {
        slotLock.lock();
        try {
            return slots.containsKey(identity);
        } finally {
            slotLock.unlock();
        }
    }

    /**
     * Parses one record, or sets it aside (v1 qualification gate 5, Q05.08): a record that cannot be parsed - a truncated
     * or corrupt copy - used to abort the whole pass and stay in place, so every pass stopped at it again, every record
     * listed after it was never delivered, and the journal filled until admission refused. Returns null when set aside.
     */
    private <T> T parse(Path record, String name, byte[] bytes, Class<T> type) throws IOException {
        try {
            return mapper.readValue(bytes, type);
        } catch (com.fasterxml.jackson.core.JacksonException unparseable) {
            setAside(record, name, unparseable);
            return null;
        }
    }

    private void setAside(Path record, String name, Exception why) throws IOException {
        Path aside = record.resolveSibling(name + UNREADABLE);
        Files.move(record, aside, StandardCopyOption.ATOMIC_MOVE);
        release(identityOf(name));
        forceDirectory();
        unreadable.increment();
        log.warn("usage journal record {} could not be parsed and was set aside intact as {}: its usage was NOT"
                + " delivered - reconcile it from the file ({}: {})", name, aside.getFileName(),
                why.getClass().getSimpleName(), why.getMessage());
    }

    private void deleteRecord(Path record) throws IOException {
        if (Files.deleteIfExists(record)) release(identityOf(record.getFileName().toString()));
    }

    private static boolean isRecord(String name) {
        return name.endsWith(".json") || name.endsWith(".intent") || name.endsWith(RESERVATION);
    }

    /**
     * Slice S3's S2: the settled record's delivery transaction committed on the request path, so the record has done
     * its work. A failure to remove it is not a failure of accounting - the record replays later and lands
     * ALREADY_SETTLED - so it is counted and logged, never thrown at the request.
     */
    public void delivered(UUID eventId) {
        if (!enabled()) return;
        try {
            deleteRecord(directory.resolve(eventId + ".json"));
            forceDirectory();
            delivered.increment();
        } catch (IOException failure) {
            failures.increment();
            String suffix = REPLAY_LOG.allow("delivered");
            if (suffix != null) log.warn("delivered settlement record {} could not be removed (replay will find it settled): {}{}",
                    eventId, failure.getMessage(), suffix);
        }
    }

    /**
     * Slice S3: the ledger row was delivered with the manifest OFF, and the record carried a reservation block. The
     * WHOLE record is kept - renamed, one atomic move, the same slot - so a replay with the manifest on runs the full
     * delivery from it: it can restore the ledger row if a restored database lost it, and it never acknowledges the
     * carried settlement on the manifest transaction alone (review of slice S3, P1). Turning a feature off must not
     * erase work created while it was on.
     */
    private void carryOver(Path record, UUID eventId) throws IOException {
        Files.move(record, directory.resolve(eventId + RESERVATION), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        forceDirectory();
        reservationsCarried.increment();
    }

    /** What a delivery result means for the record: done (remove it), or held (keep it, retry later). */
    private boolean recordDone(UUID eventId, SettlementDelivery.Result result) {
        switch (result) {
            case RETIRED -> settlementsRetired.increment();
            case EVIDENCE_HELD -> {
                settlementsHeld.increment();
                heldUntil.put(eventId.toString(), System.currentTimeMillis() + heldRetryMs);
                return false;
            }
            default -> { }
        }
        heldUntil.remove(eventId.toString());
        return true;
    }

    private static String identityOf(String name) {
        int dot = name.indexOf('.');
        return dot < 0 ? name : name.substring(0, dot);
    }

    private RuntimeException unavailable(Exception failure) {
        failures.increment();
        return new JournalUnavailableException(failure);
    }

    private void forceDirectory() throws IOException {
        uninterruptibly(() -> {
            try (FileChannel dir = FileChannel.open(directory, StandardOpenOption.READ)) { dir.force(true); }
        });
    }

    /** Attempts an interrupted journal operation makes before it is reported unavailable. */
    private static final int INTERRUPTED_ATTEMPTS = 3;

    @FunctionalInterface
    private interface JournalIo {
        void run() throws IOException;
    }

    /**
     * JOURNAL I/O IS NOT ABANDONED BECAUSE ITS CALLER WAS INTERRUPTED. FileChannel is interruptible: a thread whose
     * interrupt status is set, or is set while it waits in a write or force, has its channel closed with
     * ClosedByInterruptException. The two-hour mixed soak of 16-17 September lost a settlement that way - a client left a
     * stream, the dispose interrupted the Reactor worker already running the settlement, the write was refused as
     * "journal unavailable", and the request's budget reservation stayed held. An fsynced accounting record is exactly
     * the work an interrupt must not cancel. So each IDEMPOTENT unit of journal I/O runs with the interrupt status
     * cleared and is retried if an interrupt still closes its channel; the caller's interrupt is restored afterwards,
     * for whatever it meant to stop. Only idempotent units are wrapped: rerunning a rename would miscount the slots.
     */
    private static void uninterruptibly(JournalIo io) throws IOException {
        boolean interrupted = Thread.interrupted();
        try {
            for (int attempt = 1; ; attempt++) {
                try {
                    io.run();
                    return;
                } catch (java.nio.channels.ClosedByInterruptException closed) {
                    interrupted |= Thread.interrupted();
                    if (attempt >= INTERRUPTED_ATTEMPTS) throw closed;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    public long pending() {
        if (!enabled()) return 0;
        try (var paths = Files.list(directory)) {
            return paths.filter(p -> isRecord(p.toString())).count();
        } catch (IOException e) { return maxEntries; }
    }

    /** The identities holding a slot: the distinct name prefixes (before the first dot) of every pending record,
     *  request rows, request intents and dispatch records alike. What {@code journal-max-entries} bounds. */
    Set<String> pendingIdentities() {
        slotLock.lock();
        try {
            return new HashSet<>(slots.keySet());
        } finally {
            slotLock.unlock();
        }
    }

    /**
     * One replay pass: delivers batches until the journal is caught up (a batch comes back short), a delivery fails (the
     * rest stays durable for the next pass) or the thread is interrupted. It used to deliver one batch per interval, a
     * fixed cap of 100 records per second by default, while a gateway serving 100 requests per second writes about 200;
     * the journal filled and refused requests (15 September replay-capacity measurement). The batch size now sizes each
     * round, not the rate. Called by the journal's own replay thread ({@link #startReplay}) with a fixed delay between
     * passes, so passes never overlap.
     */
    public void replay() {
        if (!enabled()) return;
        while (!Thread.currentThread().isInterrupted()) {
            int delivered = replayBatch();
            if (delivered < replayBatchSize) return;
        }
    }

    /**
     * @return the records delivered, or -1 when a delivery failed and the pass must stop
     *
     * <p>Two listings, each its own batch (review of slice S3, P1): the ordinary records first, then - only with the
     * manifest on - the carried obligations. A carried file that cannot be processed yet, or a held record under
     * its retry backoff, is skipped BEFORE the batch limit applies, so ineligible files never consume the batch that
     * ordinary usage and dispatch records need (250 carried files and a batch of one starved a single usage record
     * forever in the review's probe).
     */
    private int replayBatch() {
        SettlementDelivery deliver = delivery;
        boolean manifestOn = deliver != null && deliver.enabled();
        int delivered = deliverBatch(".json", manifestOn);
        if (delivered < 0) return -1;
        if (manifestOn && delivered < replayBatchSize) {
            int carried = deliverBatch(RESERVATION, true);
            if (carried < 0) return -1;
            delivered += carried;
        }
        return delivered;
    }

    private boolean eligible(Path path) {
        String name = path.getFileName().toString();
        Long until = heldUntil.get(identityOf(name));
        return until == null || until <= System.currentTimeMillis();
    }

    private int deliverBatch(String kind, boolean manifestOn) {
        int deliveredNow = 0;
        Path current = null;
        try (var paths = Files.list(directory)) {
            for (Path path : paths.filter(p -> p.toString().endsWith(kind)).filter(this::eligible).limit(replayBatchSize).toList()) {
                current = path;
                String name = path.getFileName().toString();
                SettlementDelivery deliver = delivery;
                byte[] bytes;
                try {
                    bytes = Files.readAllBytes(path);
                } catch (java.nio.file.NoSuchFileException deliveredMeanwhile) {
                    // Slice S3: the request thread removes a settled record the instant its delivery transaction
                    // commits (S2), and this pass listed the record before that. Nothing that removes a record
                    // leaves work behind, so a record gone between the listing and the read is delivered, not
                    // failed (the first in-line run on the S3 code counted 777 of these as replay failures).
                    continue;
                }
                // v1 qualification gate 5 (Q05.08): only PARSING is isolated per record (parse(): an unparseable record
                // is set aside intact and the pass goes on); a delivery failure still aborts the pass and keeps the
                // record for retry (the outer catch).
                if (name.endsWith(RESERVATION)) {
                    // A carried-over obligation: the whole settled record, run through the full delivery (the ledger
                    // row restored if a restored database lost it); listed only with the manifest on.
                    UsageEvent event = parse(path, name, bytes, UsageEvent.class);
                    if (event == null) continue;
                    if (!recordDone(event.getEventId(), deliver.deliver(event, repository))) continue;
                } else if (name.endsWith(DISPATCH_SETTLED)) {
                    // V52: a dispatch record is never a usage row; it replays to its own table, idempotently.
                    ProviderDispatchRepository dispatches = dispatchRepository;
                    if (dispatches == null) throw new IllegalStateException("dispatch record found with no dispatch repository");
                    ProviderDispatch dispatch = parse(path, name, bytes, ProviderDispatch.class);
                    if (dispatch == null) continue;
                    if (!dispatches.existsByDispatchId(dispatch.getDispatchId())) dispatches.saveAndFlush(dispatch);
                } else {
                    UsageEvent event = parse(path, name, bytes, UsageEvent.class);
                    if (event == null) continue;
                    if (event.getSettlement() != null && manifestOn) {
                        // Slice S3's S1 from the journal: the row, the charges and SETTLED in one transaction,
                        // idempotent on the event id - a rolled-back or unacknowledged delivery lands here once.
                        if (!recordDone(event.getEventId(), deliver.deliver(event, repository))) continue;
                    } else {
                        if (!repository.existsByEventId(event.getEventId())) repository.saveAndFlush(event);
                        if (event.getSettlement() != null) {
                            carryOver(path, event.getEventId());   // the record lives on under another name
                            delivered.increment();
                            deliveredNow++;
                            continue;
                        }
                    }
                }
                deleteRecord(path);
                forceDirectory();
                delivered.increment();
                deliveredNow++;
            }
            return deliveredNow;
        } catch (Exception failure) {
            // Keep the file, including on an uncertain database acknowledgement. event_id makes replay idempotent.
            // The counter alone could not say WHY a replay kept failing (the journal drill of 17 September needed a
            // diagnostic build to see AccessDeniedException). The record is named by its file - identities only,
            // never contents - and the line is rate-limited so a permanent failure stays one line a minute.
            replayFailures.increment();
            String suffix = REPLAY_LOG.allow("replay");
            if (suffix != null) {
                log.warn("usage journal replay failed on {} ({} delivered in this batch): {}: {}{}",
                        current == null ? "(listing the journal)" : current.getFileName(), deliveredNow,
                        failure.getClass().getName(), failure.getMessage(), suffix, failure);
            }
            return -1;
        }
    }

    /**
     * Starts replay on the journal's OWN thread, every {@code journal-replay-interval-ms} after the previous pass ends.
     * Not {@code @Scheduled} (review of the 15 September stores smoke): Spring runs every fixed-delay job on one shared
     * scheduler thread, and a pass that drains a backlog runs for as long as the backlog lasts, so it delayed the cache
     * write admission, the budget store checks and the reconcilers. Started by Spring after construction; a journal built
     * directly (tests) replays only when told to.
     */
    @jakarta.annotation.PostConstruct
    void startReplay() {
        if (!enabled() || replayExecutor != null) return;
        java.util.concurrent.ScheduledExecutorService executor =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "usage-journal-replay");
                    thread.setDaemon(true);
                    return thread;
                });
        // A task that throws is never run again by a scheduled executor, so a pass must never throw out of here.
        executor.scheduleWithFixedDelay(() -> {
            try {
                replay();
            } catch (RuntimeException unexpected) {
                replayFailures.increment();
            }
        }, replayIntervalMs, replayIntervalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        replayExecutor = executor;
    }

    @PreDestroy
    public void close() throws IOException {
        java.util.concurrent.ScheduledExecutorService executor = replayExecutor;
        if (executor != null) {
            executor.shutdownNow();   // interrupts a draining pass between records
            try {
                executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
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
