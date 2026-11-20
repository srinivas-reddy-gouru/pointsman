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
import java.util.Set;
import java.util.UUID;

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
 * I/O. L7 additionally serializes writers and replay per identity and pins each directory incarnation. A failed
 * replacement keeps its previous record; only an empty identity can release its slot. Different identities can
 * write/force concurrently. Directory creation has one worker and bounded admission waiters; empty closed epochs
 * are removed before their bounded slot names are reused.
 *
 * <p><b>Bounded I/O (28 September).</b> "Concurrently" had no upper bound: under a 50 ms storage delay about 150 units
 * blocked at once, each holding a descriptor and a compensating carrier, while new requests kept arriving. At most
 * {@code journal-io-concurrency} filesystem units now run; the rest wait in arrival order, and a NEW request identity is
 * refused (503 accounting_unavailable, before any provider send) while {@code journal-io-admission-waiting} units wait.
 * Settlements are never refused and never time out. The bound is on journal units, not requests: callers waiting for
 * epoch creation and settlements of admitted identities are outside the admission count, and concurrent HTTP request
 * lifecycles (not settlement work that outlives a client disconnect) are bounded at ingress by
 * {@code pointsman.intake.max-in-flight}. See {@link JournalIoLimiter}.
 *
 * <p><b>One directory force per step (29 October 2026, read-bypass p99 investigation).</b> A request's journal
 * protocol used to force its epoch directory seven times on the request thread: once after each of the four record
 * renames and once after each of the three unlinks that follow them (the dispatch intent when its settled record
 * lands, the request intent when the row lands, the row when its delivery committed). The instrumented diagnostic of
 * 29 October measured about nine forces of a millisecond or more per read-bypass request, twelve to thirteen
 * milliseconds of a thirty-two millisecond median, each a serial wait with its own tail. Now a step that writes a
 * record and unlinks the one it replaces is ONE filesystem unit: the record is written, forced and renamed, the
 * replaced name is unlinked, and the directory is forced ONCE - likewise the request intent and the first dispatch
 * intent, written together immediately before the send ({@link #beginRequestAndDispatch}). Nothing about what is
 * durable before what changed: every durable state a crash can leave behind after this change (no record; the new
 * record present beside the one it replaces; the replacement complete) was reachable before it, and the one state
 * the second force used to add - the replaced name durably gone - is the state the next unit on the directory
 * reaches anyway. Boot recovery ({@link JournalRecovery}) and replay already resolve a settled record found beside
 * its intent. The S2 unlink after a committed delivery keeps its own force: nothing follows it in the request.
 */
@Component
public class UsageJournal implements AutoCloseable {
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
    private final io.micrometer.core.instrument.Counter archivedHeld;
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

    /** Indexed .json/.intent/.reservation records, serialized per identity and pinned to an epoch incarnation.
     * Quarantine is retained separately and must never be mistaken for delivered accounting. */
    private JournalEpochStore store;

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
                        @Value("${pointsman.usage.journal-replay-interval-ms:1000}") long replayIntervalMs,
                        @Value("${pointsman.usage.journal-epoch-identities:1024}") int epochIdentities,
                        @Value("${pointsman.usage.journal-max-retained-epochs:32}") int retainedEpochs,
                        @Value("${pointsman.usage.journal-epoch-max-age-ms:60000}") long epochAgeMs,
                        @Value("${pointsman.usage.journal-epoch-create-wait-ms:250}") long epochWaitMs,
                        @Value("${pointsman.usage.journal-name-budget-bytes:268435456}") long nameBudget,
                        @Value("${pointsman.fallback.max-attempts:5}") int fallbackAttempts,
                        io.github.resilience4j.retry.RetryRegistry retries,
                        @Value("${pointsman.usage.journal-io-concurrency:16}") int ioConcurrency,
                        @Value("${pointsman.usage.journal-io-admission-waiting:64}") int ioAdmissionWaiting,
                        @Value("${pointsman.usage.journal-admission-wait-ms:0}") long admissionWaitMs,
                        @Value("${pointsman.usage.journal-admission-max-waiters:64}") int admissionMaxWaiters) throws IOException {
        this(repository, meters, directory, maxEntries, replayBatchSize, replayIntervalMs,
                directory.isBlank() ? JournalEpochStore.Options.defaults()
                        : new JournalEpochStore.Options(epochIdentities, retainedEpochs, epochAgeMs, epochWaitMs,
                                nameBudget, dispatchLimit(fallbackAttempts, retries), ioConcurrency, ioAdmissionWaiting,
                                admissionWaitMs, admissionMaxWaiters));
    }

    private static int dispatchLimit(int fallbackAttempts, io.github.resilience4j.retry.RetryRegistry retries) {
        int maximum = retries.getDefaultConfig().getMaxAttempts();
        for (var retry : retries.getAllRetries()) maximum = Math.max(maximum, retry.getRetryConfig().getMaxAttempts());
        return Math.multiplyExact(Math.max(1, fallbackAttempts), maximum);
    }

    public UsageJournal(UsageEventRepository repository, MeterRegistry meters, String directory, int maxEntries,
                        int replayBatchSize, long replayIntervalMs) throws IOException {
        this(repository, meters, directory, maxEntries, replayBatchSize, replayIntervalMs, JournalEpochStore.Options.defaults());
    }

    UsageJournal(UsageEventRepository repository, MeterRegistry meters, String directory, int maxEntries,
                 int replayBatchSize, long replayIntervalMs, JournalEpochStore.Options epochOptions) throws IOException {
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
        this.archivedHeld = meters.counter("gateway.usage.journal.held_archived");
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
            try {
                JournalRecovery.recover(this.directory, mapper);
                store = new JournalEpochStore(this.directory, epochOptions, maxEntries, meters);
            } catch (IOException | RuntimeException failure) {
                if (lock != null && lock.isValid()) lock.release();
                lockChannel.close();
                throw failure;
            }
            meters.gauge("gateway.usage.journal.pending", this, UsageJournal::pending);
        }
    }

    public java.util.Map<String,Object> configuredReadiness() {
        if (!enabled()) return java.util.Map.of("enabled",false,"durableState","disabled");
        return java.util.Map.of("enabled",true,
                "durableState","journal enabled; volume durability requires deployment verification",
                "maxEntries",maxEntries,"ioConcurrency",store.limiter.concurrency(),
                "admissionWaitingQ",store.limiter.admissionWaiting(),"active",store.limiter.active(),
                "queued",store.limiter.queued(),"admissionWaitMs",store.admissionWaitMs(),
                "admissionMaxWaiters",store.admissionMaxWaiters(),"admissionWaiters",store.limiter.admissionWaiters());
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
        // The row replaced the request's own intent inside the write's unit (same identity, same directory, one
        // force). A legacy attempt intent lives under ANOTHER identity and is removed as its own unit, as before.
        if (settlesAttemptIntent != null) {
            try {
                deleteRecord(settlesAttemptIntent + ".intent");
            } catch (IOException failure) { throw unavailable(failure); }
        }
    }

    /** Mark a failed dispatch as uncertain. An error response is not proof of zero provider spend. */
    public void uncertain(UUID attempt) {
        if (!enabled() || attempt == null) return;
        try (var lease = store.acquire(attempt.toString(), attempt.toString(), false)) {
            if (lease != null) lease.move(attempt + ".intent", attempt + ".json");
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
        try (var lease = store.acquire(identity.requestId().toString(), identity.requestId().toString(), false)) {
            if (lease != null && lease.present(identity.requestId() + ".intent") != null) return;
        } catch (IOException failure) { throw unavailable(failure); }
        write(requestIntent(bundle, identity, model, provider), ".intent", null);
    }

    /** The request intent's record: a 503 {@code accounting_interrupted} row with UNKNOWN usage and zero cost, under
     *  the request id, which boot recovery turns into the request's one row if nothing ever settles it. */
    private static UsageEvent requestIntent(IdentityBundle bundle, RequestIdentity identity, String model, String provider) {
        UsageEvent intent = new UsageEvent(bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(),
                model, provider, 0, 0, 0, BigDecimal.ZERO, false, null,
                503, "accounting_interrupted", null, null, "UPSTREAM", null, "UNKNOWN");
        intent.requestIdentity(identity.requestId(), identity.clientRequestId());
        intent.journalIdentity(identity.requestId());
        return intent;
    }

    /**
     * The request's own intent (once, when absent) and one physical send's intent, both fsynced in ONE unit with one
     * directory force, immediately before the send: what {@link #beginRequest} followed by {@link #beginDispatch}
     * made durable in two units. The request intent is the first record of a NEW identity, so this is where a full or
     * saturated journal refuses the request - before anything is written and before any provider send - exactly as
     * {@link #beginRequest} refused it; a retry or a later rung of an admitted request finds its intent present and
     * writes only its own send's. Throws {@link IllegalArgumentException} when the dispatch does not belong to the
     * identity, or is not UNKNOWN.
     */
    public void beginRequestAndDispatch(IdentityBundle bundle, RequestIdentity identity, String model, String provider,
                                        ProviderDispatch dispatch) {
        if (!enabled()) return;
        if (dispatch.getOutcome() != ProviderDispatch.Outcome.UNKNOWN)
            throw new IllegalArgumentException("a dispatch intent is UNKNOWN until its outcome is observed");
        if (identity == null || identity.requestId() == null || !identity.requestId().equals(dispatch.getRequestId()))
            throw new IllegalArgumentException("a dispatch intent is journaled under its own request's identity");
        if (bundle == null) throw new IllegalStateException("durable dispatch requires an identity bundle");
        String requestId = identity.requestId().toString();
        writeUnit(requestId, requestId, java.util.List.of(
                new Pending(requestId, ".intent", requestIntent(bundle, identity, model, provider), true),
                new Pending(dispatchBase(dispatch), DISPATCH_INTENT, dispatch, false)), java.util.List.of());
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
        writeUnit(settled.getRequestId().toString(), settled.getRequestId().toString(),
                java.util.List.of(new Pending(base, DISPATCH_SETTLED, settled, false)), java.util.List.of(base + DISPATCH_INTENT));
    }

    /** {@code settlesIntent}: an attempt intent this write replaces. A full journal refuses NEW entries,
     *  never the settlement of one it already holds - the provider has been dispatched by then. */
    private void write(UsageEvent event, String suffix, UUID settlesIntent) {
        String id = event.getEventId().toString();
        // A row settling a legacy attempt intent lives under that attempt's identity until it is replaced.
        String holder = settlesIntent != null && !holdsSlot(id) && holdsSlot(settlesIntent.toString())
                ? settlesIntent.toString() : id;
        // A row (".json") replaces the request's own intent in the same unit; an intent replaces nothing.
        writeUnit(id, holder, java.util.List.of(new Pending(id, suffix, event, false)),
                ".json".equals(suffix) ? java.util.List.of(id + ".intent") : java.util.List.of());
    }

    /** One fsynced, atomically renamed record file named {@code <base><suffix>}. {@code identity} is the slot the
     *  record belongs to: capacity refuses only a record whose identity holds no slot yet, so settling or adding
     *  to a request the journal already holds is never refused - the provider has been dispatched by then. */
    private void writeRecord(String identity, String base, String suffix, Object record) {
        writeUnit(identityOf(base), identity, java.util.List.of(new Pending(base, suffix, record, false)), java.util.List.of());
    }

    /** One record of a unit: the file {@code <base><suffix>} holding {@code record}; {@code onlyIfAbsent} skips it
     *  when the identity already holds that name (the request intent, written once per request). */
    private record Pending(String base, String suffix, Object record, boolean onlyIfAbsent) { }

    /**
     * ONE bounded filesystem unit (JournalIoLimiter) under the lease of {@code fileIdentity}: every record of
     * {@code records} is written to its temporary name, forced and atomically renamed into place, in order; then the
     * directory is forced ONCE; then every name in {@code unlinks} the identity still holds is unlinked, in order,
     * WITHOUT a force of its own. The permit covers all of it and is released only after the last step returned or
     * threw. Every record and every unlinked name belongs to {@code fileIdentity}, so all of them live in the one
     * directory the single force covers; {@code capacityHolder} is the slot the unit rides on (see {@link #writeRecord}).
     *
     * <p>The force stands between the renames and the unlinks on purpose: a replaced name is removed only after the
     * record replacing it is durable, on any filesystem whose directory fsync persists the directory operations issued
     * before it - the only ordering this unit relies on. It does NOT rely on the filesystem persisting directory
     * operations in issue order (ext4 and XFS do; POSIX does not promise it and the volume check accepts any
     * persistent filesystem), which an unlink issued before the force would have needed: with reordering, the old
     * name could be gone while the new record was not yet durable, and a power loss there would have lost the record.
     * The unlink's own durability is lazy - the next force of the directory, or the filesystem's own commit - and a
     * crash before it leaves the replaced name beside its replacement, which boot recovery and replay already resolve
     * (the settled record wins, each record is delivered once).
     *
     * <p>Durable states a crash can leave: none of the unit; some of its renames; all of them; all of them with the
     * replaced names gone. A failed replacement before its rename leaves the OLD index entry intact. After a rename the
     * record is present even if a later step fails; the lease prevents replay until publication completes, and a name
     * whose unlink did not run stays indexed, exactly as a failed separate unlink used to leave it.
     */
    private void writeUnit(String fileIdentity, String capacityHolder, java.util.List<Pending> records,
                           java.util.List<String> unlinks) {
        try (var lease = store.acquire(fileIdentity, capacityHolder, true)) {
            java.util.List<Pending> writing = new java.util.ArrayList<>(records.size());
            for (Pending pending : records) {
                if (!identityOf(pending.base()).equals(fileIdentity))
                    throw new IllegalArgumentException("record " + pending.base() + " is not " + fileIdentity + "'s");
                if (pending.onlyIfAbsent() && lease.present(pending.base() + pending.suffix()) != null) continue;
                writing.add(pending);
            }
            for (String name : unlinks) {
                if (!identityOf(name).equals(fileIdentity))
                    throw new IllegalArgumentException("name " + name + " is not " + fileIdentity + "'s");
            }
            if (writing.isEmpty() && unlinks.isEmpty()) return;
            try (var permit = lease.io(JournalIoLimiter.Kind.RECORD)) {
                for (Pending pending : writing) {
                    Path destination = lease.directory().resolve(pending.base() + pending.suffix());
                    Path temporary = lease.directory().resolve(pending.base() + ".tmp");
                    byte[] bytes = mapper.writeValueAsBytes(pending.record());
                    uninterruptibly(() -> {
                        try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.CREATE,
                                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                            ByteBuffer buffer = ByteBuffer.wrap(bytes);
                            while (buffer.hasRemaining()) file.write(buffer);
                            flushGate.beforeFlush(pending.base());
                            file.force(true);
                        }
                    });
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    lease.present(pending.base() + pending.suffix(), destination);
                    store.gate.at("afterRename", destination);
                }
                store.gate.at("beforeDirectoryForce", lease.directory());
                JournalEpochStore.force(lease.directory());
                for (String name : unlinks) lease.unlink(name);   // after the force: the replacement is durable first
            }
        } catch (IOException failure) { throw unavailable(failure); }
    }

    private boolean holdsSlot(String identity) { return store.holds(identity); }

    void epochGate(JournalEpochStore.Gate gate) { store.gate = gate; }
    JournalIoLimiter ioLimiter() { return store.limiter; }
    void maintainEpochs() throws IOException { store.maintain(); }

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
        try (var lease = store.acquire(identityOf(name), identityOf(name), false)) {
            if (lease != null) lease.quarantine(name);
        }
        unreadable.increment();
        log.warn("usage journal record {} could not be parsed and was preserved in quarantine; usage was NOT delivered ({}: {})",
                name, why.getClass().getSimpleName(), why.getMessage());
    }

    private void deleteRecord(String name) throws IOException {
        try (var lease = store.acquire(identityOf(name), identityOf(name), false)) {
            if (lease != null) lease.delete(name);
        }
    }

    /**
     * Slice S3's S2: the settled record's delivery transaction committed on the request path, so the record has done
     * its work. A failure to remove it is not a failure of accounting - the record replays later and lands
     * ALREADY_SETTLED - so it is counted and logged, never thrown at the request.
     */
    public void delivered(UUID eventId) {
        if (!enabled()) return;
        try {
            deleteRecord(eventId + ".json");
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
        try (var lease = store.acquire(eventId.toString(), eventId.toString(), false)) {
            if (lease != null) lease.move(record.getFileName().toString(), eventId + RESERVATION);
        }
        reservationsCarried.increment();
    }

    /** What a delivery result means for the record: done (remove it), or held (keep it, retry later). */
    private boolean recordDone(UsageEvent event, SettlementDelivery.Result result) {
        UUID eventId = event.getEventId();
        switch (result) {
            case RETIRED -> settlementsRetired.increment();
            case EVIDENCE_HELD -> {
                settlementsHeld.increment();
                if (heldUntil.put(eventId.toString(), System.currentTimeMillis() + heldRetryMs) == null) {
                    // Step 3, B4 (P3): a held record used to be visible only as a gauge. Say once, by name, what is
                    // held and on which tag (rate-limited for a burst after a restore); the record itself is kept.
                    String suffix = HELD_LOG.allow("held");
                    if (suffix != null) {
                        log.warn("usage journal record {} is EVIDENCE_HELD: its settlement rows are absent from the database "
                                + "(a restore to before its PREPARE), so it is kept as the only evidence of tag {}'s charge; "
                                + "attest the tag including it, then archive it (POST /admin/budget/held/{}/archive){}",
                                eventId, event.getSettlement() == null ? "?" : event.getSettlement().tag, eventId, suffix);
                    }
                }
                return false;
            }
            default -> { }
        }
        heldUntil.remove(eventId.toString());
        return true;
    }

    private static final dev.pointsman.gateway.observability.RateLimitedLog HELD_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);

    /** One record the journal holds as the only evidence of a settlement (Step 3, B3/B4). */
    public record HeldRecord(UUID eventId, String fileName, SettlementReservation settlement, long costMicros,
                             String sha256) { }

    /**
     * Review 49, F4: the archived held records, read-only. An archived record is no longer replayed, but it may still be
     * evidence: a database restored to before the attestation that included it has lost that inclusion, and only the
     * archive still shows the spend. Every file must be {@code <event>.<sha256>.held.json} with bytes matching the name's
     * sha256 and an event id matching the name; one event archived twice, or both held and archived, is a conflict.
     * Anything else is a PROBLEM, listed by file name: the caller refuses to treat the evidence as complete.
     */
    public record ArchivedScan(java.util.List<HeldRecord> records, java.util.List<String> problems) { }

    private static final java.util.regex.Pattern ARCHIVED_NAME =
            java.util.regex.Pattern.compile("([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\.([0-9a-f]{64})\\.held\\.json");

    public ArchivedScan archivedHeld() {
        java.util.List<HeldRecord> records = new java.util.ArrayList<>();
        java.util.List<String> problems = new java.util.ArrayList<>();
        if (!enabled()) return new ArchivedScan(records, problems);
        java.util.Map<UUID, String> seen = new java.util.HashMap<>();
        try {
            for (Path p : store.archivedEntries()) {
                String name = p.getFileName().toString();
                var m = ARCHIVED_NAME.matcher(name);
                if (Files.isSymbolicLink(p) || !Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) || !m.matches()) {
                    problems.add(name + ": not an archived held record");
                    continue;
                }
                byte[] bytes = Files.readAllBytes(p);
                String sha = sha256(bytes);
                if (!sha.equals(m.group(2))) {
                    problems.add(name + ": bytes do not match the name's sha256 (" + sha + ")");
                    continue;
                }
                UsageEvent event;
                try {
                    event = mapper.readValue(bytes, UsageEvent.class);
                } catch (com.fasterxml.jackson.core.JacksonException unreadable) {
                    problems.add(name + ": unreadable");
                    continue;
                }
                if (event.getEventId() == null || !event.getEventId().toString().equals(m.group(1)) || event.getSettlement() == null) {
                    problems.add(name + ": its event id or settlement does not match its name");
                    continue;
                }
                String previous = seen.put(event.getEventId(), name);
                if (previous != null) {
                    problems.add(name + ": event " + event.getEventId() + " is also archived as " + previous);
                    continue;
                }
                if (heldUntil.containsKey(event.getEventId().toString())) {
                    problems.add(name + ": event " + event.getEventId() + " is both held and archived");
                    continue;
                }
                records.add(new HeldRecord(event.getEventId(), name, event.getSettlement(),
                        SettlementReservation.micros(event.getCostUsd()), sha));
            }
        } catch (IOException e) {
            throw unavailable(e);
        }
        return new ArchivedScan(records, problems);
    }

    /** The outcome of an archive request. */
    public enum Archive { ARCHIVED, ALREADY_ARCHIVED, NOT_HELD }

    /**
     * Every record currently HELD, parsed (a record that cannot be read here is skipped: quarantine owns those). Read-only;
     * it lists what this process holds - in the supported single-replica topology, the deployment's held evidence.
     */
    public java.util.List<HeldRecord> heldRecords() {
        java.util.List<HeldRecord> out = new java.util.ArrayList<>();
        if (!enabled() || heldUntil.isEmpty()) return out;
        try {
            for (var ref : store.records()) {
                String name = ref.path().getFileName().toString();
                if (!heldUntil.containsKey(identityOf(name))) continue;
                try {
                    byte[] bytes = Files.readAllBytes(ref.path());
                    UsageEvent event = mapper.readValue(bytes, UsageEvent.class);
                    if (event.getSettlement() == null) continue;
                    out.add(new HeldRecord(event.getEventId(), name, event.getSettlement(),
                            SettlementReservation.micros(event.getCostUsd()), sha256(bytes)));
                } catch (java.nio.file.NoSuchFileException | com.fasterxml.jackson.core.JacksonException gone) {
                    // delivered or set aside meanwhile
                }
            }
        } catch (IOException e) {
            throw unavailable(e);
        }
        return out;
    }

    /**
     * Step 3, B4: archive one HELD record after the operator reviewed it and attested its tag including it. The record
     * moves intact into the journal's archive area under a name carrying its sha256, stops being retried or replayed,
     * and releases the epoch slot it pinned. A repeat after it was archived is a no-op; a record that is not held is
     * refused. The caller checks the attestation; this checks only that the record is held and moves it durably.
     */
    public Archive archiveHeld(UUID eventId) {
        if (!enabled()) return Archive.NOT_HELD;
        String id = eventId.toString();
        try {
            if (!heldUntil.containsKey(id)) {
                return store.archivedHeld(id).isPresent() ? Archive.ALREADY_ARCHIVED : Archive.NOT_HELD;
            }
            for (var ref : store.records()) {
                String name = ref.path().getFileName().toString();
                if (!identityOf(name).equals(id)) continue;
                try (var lease = store.acquire(ref)) {   // the replay pass's own lease: never concurrent with a delivery
                    if (lease == null) throw new IOException("held record " + id + " is in use; retry");
                    byte[] bytes;
                    try (var permit = lease.io(JournalIoLimiter.Kind.REPLAY_READ)) { bytes = Files.readAllBytes(ref.path()); }
                    lease.archive(name, id + "." + sha256(bytes) + ".held.json");
                }
                heldUntil.remove(id);
                archivedHeld.increment();
                log.warn("usage journal record {} ARCHIVED from held evidence ({}): no longer retried or replayed", id, name);
                return Archive.ARCHIVED;
            }
            heldUntil.remove(id);
            return store.archivedHeld(id).isPresent() ? Archive.ALREADY_ARCHIVED : Archive.NOT_HELD;
        } catch (IOException e) {
            throw unavailable(e);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String identityOf(String name) {
        int dot = name.indexOf('.');
        return dot < 0 ? name : name.substring(0, dot);
    }

    private RuntimeException unavailable(Exception failure) {
        failures.increment();
        return new JournalUnavailableException(failure);
    }

    /** Attempts an interrupted journal operation makes before it is reported unavailable. */
    private static final int INTERRUPTED_ATTEMPTS = 3;

    @FunctionalInterface
    interface JournalIo {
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
    static void uninterruptibly(JournalIo io) throws IOException {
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

    public long pending() { return enabled() ? store.pending() : 0; }

    Set<String> pendingIdentities() { return store.pendingIdentities(); }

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
        try {
            for (var ref : store.records().stream().filter(r -> r.path().toString().endsWith(kind))
                    .filter(r -> eligible(r.path())).toList()) {
                if (deliveredNow >= replayBatchSize) break;
                Path path = ref.path();
                try (var lease = store.acquire(ref)) {
                    if (lease == null) continue;
                    current = path;
                    String name = path.getFileName().toString();
                    SettlementDelivery deliver = delivery;
                    byte[] bytes;
                    try (var permit = lease.io(JournalIoLimiter.Kind.REPLAY_READ)) {   // released before parse/setAside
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
                        if (!recordDone(event, deliver.deliver(event, repository))) continue;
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
                            if (!recordDone(event, deliver.deliver(event, repository))) continue;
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
                    lease.delete(name);
                    delivered.increment();
                    deliveredNow++;
                }
                if (deliveredNow >= replayBatchSize) break;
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
        if (store != null) store.close();
        if (lock != null && lock.isValid()) lock.release();
        if (lockChannel != null) lockChannel.close();
    }

    public static final class JournalUnavailableException extends dev.pointsman.gateway.exception.GatewayException {
        public JournalUnavailableException(Exception cause) {
            super("Durable usage accounting is unavailable; retry after journal recovery", null, null,
                    503, "service_unavailable", dev.pointsman.gateway.exception.ErrorCodes.ACCOUNTING_UNAVAILABLE, cause);
        }
        @Override public boolean isRetryable() { return false; }
        /** True when the journal refused a NEW identity (capacity, io_saturated, epoch ring): nothing was written for
         *  it, so a request refused here was never dispatched and holds nothing to settle. False for every other
         *  journal failure, where records may exist and recovery owns them. */
        public boolean admissionRefused() { return getCause() instanceof JournalEpochStore.AdmissionRefused; }
    }

    /** True only for the TYPED journal-admission refusal of a new identity ({@link JournalUnavailableException} whose
     *  cause is the store's admission refusal) - never inferred from a status or the accounting_unavailable code, and
     *  false for every real journal I/O failure. */
    public static boolean isAdmissionRefusal(Throwable e) {
        return e instanceof JournalUnavailableException u && u.admissionRefused();
    }

    public static String admissionRefusalReason(Throwable e) {
        return e instanceof JournalUnavailableException u && u.getCause() instanceof JournalEpochStore.AdmissionRefused r
                ? r.reason : null;
    }
}
