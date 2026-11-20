package dev.pointsman.gateway.tenancy;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

/** Bounded directory lifetime for the delivery journal. The index lock never covers I/O.
 * A lease serializes ONE identity (including replay), and pins its directory incarnation.
 * Namespace snapshots carry the incarnation object, not just a reusable slot pathname.
 * Filesystem names/bytes are an estimate: this is not a portable kernel-memory guarantee. */
final class JournalEpochStore implements AutoCloseable {
    record Options(int identities, int retained, long ageMs, long waitMs, long budgetBytes, int dispatches,
                   int ioConcurrency, int ioAdmissionWaiting, long admissionWaitMs, int admissionMaxWaiters) {
        static final int IO_CONCURRENCY = 16, IO_ADMISSION_WAITING = 64;
        static Options defaults() { return new Options(1024, 32, 60_000, 250, 256L * 1024 * 1024, 10); }
        /** The epoch limits with the default journal I/O bounds. */
        Options(int identities, int retained, long ageMs, long waitMs, long budgetBytes, int dispatches) {
            this(identities, retained, ageMs, waitMs, budgetBytes, dispatches, IO_CONCURRENCY, IO_ADMISSION_WAITING);
        }
        Options(int identities, int retained, long ageMs, long waitMs, long budgetBytes, int dispatches,
                int ioConcurrency, int ioAdmissionWaiting) {
            this(identities, retained, ageMs, waitMs, budgetBytes, dispatches, ioConcurrency, ioAdmissionWaiting, 0, 64);
        }
        Options {
            if (identities < 1 || retained < 2 || retained > 256 || ageMs < 1 || waitMs < 1 || dispatches < 1)
                throw new IllegalArgumentException("Invalid journal epoch limits (retained must be 2..256)");
            if (ioConcurrency < 1 || ioConcurrency > 256)
                throw new IllegalArgumentException("pointsman.usage.journal-io-concurrency must be 1..256");
            if (ioAdmissionWaiting < 1 || ioAdmissionWaiting > 100_000)
                throw new IllegalArgumentException("pointsman.usage.journal-io-admission-waiting must be 1..100000");
            if (admissionWaitMs < 0 || admissionWaitMs > 30_000)
                throw new IllegalArgumentException("pointsman.usage.journal-admission-wait-ms must be 0..30000");
            if (admissionMaxWaiters < 1 || admissionMaxWaiters > 100_000)
                throw new IllegalArgumentException("pointsman.usage.journal-admission-max-waiters must be 1..100000");
            long estimate = Math.multiplyExact(Math.multiplyExact((long) identities, retained),
                    Math.multiplyExact(3L + 2L * dispatches, 320L));
            if (budgetBytes < estimate) throw new IllegalArgumentException(
                    "Journal estimated name footprint " + estimate + " exceeds journal-name-budget-bytes " + budgetBytes);
        }
        long estimatedBytes() { return (long) identities * retained * (3L + 2L * dispatches) * 320L; }
    }
    enum State { CREATING, PREPARED, OPEN, CLOSED, REMOVING }
    static final class Epoch {
        final Path path;
        State state;
        int admitted, pins;
        final long created = System.nanoTime();
        Epoch(Path path, State state) { this.path = path; this.state = state; }
    }
    static final class Identity {
        final String id;
        final Epoch epoch;
        final ReentrantLock operation = new ReentrantLock();
        final Map<String, Path> names = new HashMap<>();
        int users;
        boolean uncertainQuarantine;
        Identity(String id, Epoch epoch) { this.id = id; this.epoch = epoch; }
    }
    record Ref(Epoch epoch, Path path) { }
    interface Gate { void at(String point, Path path) throws IOException; }
    volatile Gate gate = (point, path) -> { };
    private final Path root;
    private final Options options;
    long admissionWaitMs() { return options.admissionWaitMs(); }
    int admissionMaxWaiters() { return options.admissionMaxWaiters(); }
    private final int capacity;
    private final MeterRegistry meters;
    private final ReentrantLock index = new ReentrantLock();
    private final Map<Path, Epoch> epochs = new LinkedHashMap<>();
    private final Map<String, Identity> identities = new HashMap<>();
    private final ScheduledExecutorService maintenance;
    private CompletableFuture<Void> creation;
    private Epoch open;
    private boolean closing;
    private final Epoch legacy;
    /** Bounds concurrent journal filesystem units and refuses new identities while too many wait (JournalIoLimiter).
     *  Epoch creation/removal (one maintenance thread), replay's listing (one thread) and the quarantine gauge are
     *  deliberately NOT gated: each adds at most one ungated unit, and gating creation would queue it behind the
     *  saturation admissions are waiting on. Not a deadlock (review F3 corrected an earlier comment): acquire waits for
     *  creation BEFORE tryReserveAdmission and holds no permit, and a permit holder never waits for an epoch. Those
     *  creation waiters are therefore outside the limiter's queued count; their wait is bounded by waitMs. */
    final JournalIoLimiter limiter;

    JournalEpochStore(Path root, Options options, int capacity, MeterRegistry meters) throws IOException {
        this.root = root; this.options = options; this.capacity = capacity; this.meters = meters;
        this.limiter = new JournalIoLimiter(options.ioConcurrency(), options.ioAdmissionWaiting(), meters);
        legacy = new Epoch(root, State.CLOSED);
        for (Path dir : directories(root)) {
            if (!dir.equals(root)) epochs.put(dir, new Epoch(dir, State.CLOSED));
        }
        // Boot recovery has already resolved duplicates. Remaining split identities fail closed.
        for (Path dir : directories(root)) {
            Epoch epoch = dir.equals(root) ? legacy : epochs.get(dir);
            try (var files = Files.list(dir)) {
                for (Path path : files.filter(p -> isRecord(p.getFileName().toString())).toList()) {
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Nonregular journal record " + path);
                    String id = identity(path.getFileName().toString());
                    Identity node = identities.computeIfAbsent(id, k -> new Identity(k, epoch));
                    if (node.epoch != epoch) throw new IOException("Split journal identity requires reconciliation: " + id);
                    node.names.put(path.getFileName().toString(), path);
                }
            }
        }
        maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "usage-journal-epochs"); t.setDaemon(true); return t;
        });
        meters.gauge("gateway.usage.journal.name_bound_bytes", options, Options::estimatedBytes);
        meters.gauge("gateway.usage.journal.retained_limit", options, Options::retained);
        for (State state : State.values()) meters.gauge("gateway.usage.journal.epochs",
                io.micrometer.core.instrument.Tags.of("state", state.name().toLowerCase(Locale.ROOT)), this,
                s -> s.epochCount(state));
        meters.gauge("gateway.usage.journal.quarantine_records", this, s -> s.quarantineCount());
        // Storage monitoring (prompt 34 / review 35, J8): the journal volume's free space, so a filling volume - quarantine
        // included, which is never erased automatically - is seen BEFORE it shows up as admission refusals. -1 = unreadable.
        meters.gauge("gateway.usage.journal.volume_usable_bytes", this, JournalEpochStore::volumeUsableBytes);
        meters.gauge("gateway.usage.journal.identities", this, JournalEpochStore::identityCount);
        maintenance.scheduleWithFixedDelay(this::maintainSafely, 200, 200, TimeUnit.MILLISECONDS);
    }

    /** Strictly one level of known directories; never follow symlinks or ignore unrecognized storage. */
    static List<Path> directories(Path root) throws IOException {
        List<Path> dirs = new ArrayList<>(); dirs.add(root);
        try (var children = Files.list(root)) {
            for (Path p : children.toList()) {
                if (Files.isSymbolicLink(p)) throw new IOException("Symlink in journal: " + p);
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    if (p.getFileName().toString().matches("s[0-9a-f]{2}")) dirs.add(p);
                    // q/ quarantine and a/ archived held evidence (Step 3, B4) are kept on the volume, never replayed
                    else if (!p.getFileName().toString().equals("q") && !p.getFileName().toString().equals("a")) {
                        throw new IOException("Unknown journal directory " + p);
                    }
                }
            }
        }
        return dirs;
    }
    static boolean isRecord(String name) { return name.endsWith(".json") || name.endsWith(".intent") || name.endsWith(".reservation"); }
    static String identity(String name) { int dot = name.indexOf('.'); return dot < 0 ? name : name.substring(0, dot); }
    static void force(Path dir) throws IOException {
        UsageJournal.uninterruptibly(() -> {
            try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) { channel.force(true); }
        });
    }
    private int epochCount(State state) {
        index.lock(); try { return (int) epochs.values().stream().filter(e -> e.state == state).count(); }
        finally { index.unlock(); }
    }
    /** Usable bytes on the journal root's filesystem; -1 when the file store cannot be read (unavailable is not empty). */
    long volumeUsableBytes() {
        try { return Files.getFileStore(root).getUsableSpace(); } catch (IOException | RuntimeException e) { return -1; }
    }
    /** Records archived from held evidence (Step 3, B4), in {@code a/}; -1 when the directory cannot be read. */
    long archivedHeldCount() {
        Path a = root.resolve("a");
        if (!Files.isDirectory(a)) return 0;
        try (var paths = Files.list(a)) {
            return paths.filter(p -> p.getFileName().toString().endsWith(".held.json")).count();
        } catch (IOException e) { return -1; }
    }
    /** Every entry of {@code a/} (review 49, F4: read-only reconciliation of archived held evidence). Empty when the
     *  directory does not exist; an IOException when it cannot be listed - never an empty answer for an unreadable one. */
    List<Path> archivedEntries() throws IOException {
        Path a = root.resolve("a");
        if (!Files.exists(a, LinkOption.NOFOLLOW_LINKS)) return List.of();
        if (Files.isSymbolicLink(a) || !Files.isDirectory(a, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("the journal archive is not a directory: " + a);
        }
        try (var paths = Files.list(a)) {
            return paths.sorted().toList();
        }
    }
    /** Whether an archived copy of the record with this identity exists in {@code a/} (an archive repeat is a no-op). */
    java.util.Optional<Path> archivedHeld(String identity) {
        Path a = root.resolve("a");
        if (!Files.isDirectory(a)) return java.util.Optional.empty();
        try (var paths = Files.list(a)) {
            return paths.filter(p -> p.getFileName().toString().startsWith(identity + ".")
                    && p.getFileName().toString().endsWith(".held.json")).findFirst();
        } catch (IOException e) { return java.util.Optional.empty(); }
    }
    long quarantineCount() {
        long legacyCount;
        try (var paths = Files.list(root)) {
            legacyCount = paths.filter(p -> p.getFileName().toString().endsWith(".unreadable")).count();
        } catch (IOException e) { return -1; }
        Path q = root.resolve("q");
        try {
            if (!Files.readAttributes(q, java.nio.file.attribute.BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).isDirectory()) return -1;
            try (var paths = Files.list(q)) { return legacyCount + paths.count(); }
        } catch (NoSuchFileException absent) { return legacyCount; }
        catch (IOException e) { return -1; } // unavailable is not empty
    }
    Set<String> pendingIdentities() {
        index.lock(); try { return new HashSet<>(identities.keySet()); } finally { index.unlock(); }
    }
    int identityCount() {
        index.lock(); try { return identities.size(); } finally { index.unlock(); }
    }
    boolean holds(String id) {
        index.lock(); try { return identities.containsKey(id); } finally { index.unlock(); }
    }
    long pending() {
        index.lock(); try { return identities.values().stream().mapToLong(n -> n.names.size()).sum(); }
        finally { index.unlock(); }
    }
    /** A NEW identity refused before anything was created: no file, no index entry, no epoch admission. */
    static final class AdmissionRefused extends IOException {
        final String reason;
        AdmissionRefused(String reason) { super("Usage journal admission refused: " + reason); this.reason = reason; }
    }
    /** Diagnostic only (follow-up 2): how long a NEW identity's admission decision took, from acquire entry to a lease or
     *  a refusal - the index lock and any wait for epoch creation. Bounded tags: outcome and a closed reason set. */
    private io.micrometer.core.instrument.Timer admissionTimer(String outcome, String reason) {
        return io.micrometer.core.instrument.Timer.builder("gateway.usage.journal.admission.duration")
                .description("Time from a new journal identity's acquire to its lease or refusal")
                .tags("outcome", outcome, "reason", reason)
                .serviceLevelObjectives(java.time.Duration.ofMillis(1), java.time.Duration.ofMillis(5),
                        java.time.Duration.ofMillis(10), java.time.Duration.ofMillis(25), java.time.Duration.ofMillis(50),
                        java.time.Duration.ofMillis(100), java.time.Duration.ofMillis(250), java.time.Duration.ofMillis(500),
                        java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(5))
                .register(meters);
    }
    private IOException refused(String reason) {
        meters.counter("gateway.usage.journal.admission_refused", "reason", reason).increment();
        try { gate.at("admissionRefused", root); } catch (IOException ignored) { }   // test seam; a no-op in production
        return new AdmissionRefused(reason);
    }

    Lease acquire(String id, String capacityHolder, boolean create) throws IOException {
        long entered = System.nanoTime();
        long deadline = options.admissionWaitMs() == 0 ? entered + TimeUnit.MILLISECONDS.toNanos(options.waitMs()) : 0;
        long admissionDeadline = entered + TimeUnit.MILLISECONDS.toNanos(options.admissionWaitMs());
        boolean interrupted = Thread.interrupted();
        boolean fresh = false;   // this call is admitting a NEW identity (diagnostic timing only)
        JournalIoLimiter.AdmissionWaiter admissionWaiter = null;
        try {
            for (;;) {
                CompletableFuture<Void> wait = null;
                Identity node;
                boolean reserved = false;
                boolean waitForAdmission = false;
                index.lock();
                try {
                    if (closing) {
                        if (admissionWaiter != null) throw refused("admission_closed");
                        throw new IOException("Journal is closing");
                    }
                    node = identities.get(id);
                    if (node == null && !create) return null;
                    if (node == null) {
                        fresh = true;
                        Identity holder = identities.get(capacityHolder);
                        if (holder == null && identities.size() >= capacity) throw refused("capacity");
                        if (holder != null) {
                            node = new Identity(id, holder.epoch); identities.put(id, node);
                        } else {
                            switchOpen();
                            if (open != null && open.admitted < options.identities()) {
                                // The same boundary as capacity: only a NEW capacity identity is refused, and before
                                // anything exists - no index entry, no epoch admission, no file to clean up.
                                if (options.admissionWaitMs() > 0) {
                                    if (interrupted || Thread.currentThread().isInterrupted()) throw refused("admission_cancelled");
                                    if (System.nanoTime() >= admissionDeadline) throw refused("admission_wait_timeout");
                                }
                                if (!limiter.tryReserveAdmission(admissionWaiter)) {
                                    if (options.admissionWaitMs() == 0) throw refused("io_saturated");
                                    if (admissionWaiter == null) {
                                        admissionWaiter = limiter.registerAdmissionWaiter(options.admissionMaxWaiters());
                                        if (admissionWaiter == null) throw refused("admission_wait_full");
                                    }
                                    waitForAdmission = true;
                                } else {
                                    reserved = true;
                                    node = new Identity(id, open); identities.put(id, node); open.admitted++;
                                }
                            }
                        }
                    }
                    if (node != null) {
                        // A competing legacy attempt may have created this identity during our wait. Do not
                        // retain the FIFO head while waiting for that identity's operation lock.
                        if (admissionWaiter != null) admissionWaiter.close();
                        node.users++; node.epoch.pins++;
                        // Pin before leaving index lock. The operation lock is acquired outside it.
                        wait = null;
                    } else if (!waitForAdmission) {
                        wait = prepareLocked();
                        if (wait == null) throw refused("ring_exhausted");
                    }
                } finally { index.unlock(); }
                if (waitForAdmission) {
                    gate.at("beforeAdmissionWait", root);
                    try {
                        switch (admissionWaiter.await(admissionDeadline)) {
                            case TIMED_OUT -> throw refused("admission_wait_timeout");
                            case CLOSED -> throw refused("admission_closed");
                            case READY -> { } // Retry every store condition under index; waking reserves nothing.
                        }
                    } catch (InterruptedException cancelled) {
                        interrupted = true;
                        throw refused("admission_cancelled");
                    }
                    continue;
                }
                if (node != null) {
                    node.operation.lock();
                    Lease lease = new Lease(node, reserved);
                    try {
                        if (node.uncertainQuarantine) throw new IOException("Uncertain quarantine requires restart/reconciliation: " + id);
                        gate.at("afterResolve", node.epoch.path);
                        if (fresh) admissionTimer("admitted", "none").record(System.nanoTime() - entered, TimeUnit.NANOSECONDS);
                        return lease;
                    }
                    catch (IOException | RuntimeException e) { lease.close(); throw e; }
                }
                if (deadline == 0) deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(options.waitMs());
                long left = deadline - System.nanoTime();
                if (options.admissionWaitMs() > 0) left = Math.min(left, admissionDeadline - System.nanoTime());
                if (left <= 0) throw refused("epoch_create_timeout");
                try { wait.get(left, TimeUnit.NANOSECONDS); }
                catch (InterruptedException e) {
                    interrupted = true;
                    if (options.admissionWaitMs() > 0) throw refused("admission_cancelled");
                }
                catch (TimeoutException e) { throw refused("epoch_create_timeout"); }
                catch (ExecutionException e) {
                    IOException failure = refused("epoch_create_failed");
                    failure.initCause(e.getCause()); throw failure;
                }
            }
        } catch (AdmissionRefused refused) {
            admissionTimer("refused", refused.reason).record(System.nanoTime() - entered, TimeUnit.NANOSECONDS);
            throw refused;
        } finally {
            if (admissionWaiter != null) admissionWaiter.close();
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
    private void switchOpen() {
        if (open != null && open.admitted < options.identities()
                && System.nanoTime() - open.created < TimeUnit.MILLISECONDS.toNanos(options.ageMs())) return;
        Epoch prepared = epochs.values().stream().filter(e -> e.state == State.PREPARED).findFirst().orElse(null);
        if (prepared != null) {
            if (open != null) open.state = State.CLOSED;
            open = prepared; open.state = State.OPEN;
        } else if (open != null && open.admitted >= options.identities()) {
            open.state = State.CLOSED; open = null;
        }
    }
    /** Called under index lock. One bounded worker owns creation, even after waiters time out. */
    private CompletableFuture<Void> prepareLocked() {
        if (creation != null) return creation;
        if (epochs.values().stream().anyMatch(e -> e.state == State.PREPARED)) return CompletableFuture.completedFuture(null);
        if (closing || epochs.size() >= options.retained()) return null;
        Epoch selected = null;
        for (int i = 0; i < options.retained(); i++) {
            Path path = root.resolve(String.format(Locale.ROOT, "s%02x", i));
            if (!epochs.containsKey(path)) { selected = new Epoch(path, State.CREATING); break; }
        }
        if (selected == null) return null;
        Epoch epoch = selected;
        epochs.put(epoch.path, epoch); // reserve the incarnation BEFORE mkdir, including timed-out creations
        CompletableFuture<Void> result = new CompletableFuture<>(); creation = result;
        maintenance.execute(() -> {
            boolean made = false;
            try {
                Files.createDirectory(epoch.path); made = true;
                gate.at("beforeRootFsync", epoch.path); force(root);
                index.lock(); try { epoch.state = State.PREPARED; } finally { index.unlock(); }
                result.complete(null);
            } catch (Throwable failure) {
                boolean pathExists = made || !Files.notExists(epoch.path, LinkOption.NOFOLLOW_LINKS);
                index.lock();
                try {
                    // An uncertain or pre-existing path is kept, not reused. Cleanup verifies it is empty.
                    if (pathExists) epoch.state = State.CLOSED;
                    else epochs.remove(epoch.path, epoch);
                } finally { index.unlock(); }
                result.completeExceptionally(failure);
            } finally {
                index.lock(); try { if (creation == result) creation = null; } finally { index.unlock(); }
            }
        });
        return result;
    }
    private void maintainSafely() {
        try { maintain(); }
        catch (Exception e) { meters.counter("gateway.usage.journal.epoch_removal_failures", "reason", "maintenance").increment(); }
    }
    void maintain() throws IOException {
        List<Epoch> remove = new ArrayList<>();
        index.lock();
        try {
            if (closing) return;
            switchOpen();
            for (Epoch e : epochs.values()) {
                if (e.state == State.CLOSED && e.pins == 0 && identities.values().stream().noneMatch(n -> n.epoch == e)) {
                    e.state = State.REMOVING; remove.add(e);
                }
            }
        } finally { index.unlock(); }
        for (Epoch e : remove) {
            boolean removed = false;
            try {
                gate.at("beforeRmdir", e.path);
                try (var entries = Files.list(e.path)) {
                    if (entries.findAny().isPresent()) throw new IOException("Epoch contains unindexed entries");
                }
                Files.delete(e.path); force(root); removed = true;
                meters.counter("gateway.usage.journal.epoch_removals").increment();
            } catch (NoSuchFileException absent) {
                try { force(root); removed = true; }
                catch (IOException failure) {
                    meters.counter("gateway.usage.journal.epoch_removal_failures", "reason", "parent_fsync").increment();
                }
            }
            catch (IOException failure) {
                meters.counter("gateway.usage.journal.epoch_removal_failures", "reason", "not_empty_or_io").increment();
            } finally {
                index.lock();
                try { if (removed) epochs.remove(e.path, e); else e.state = State.CLOSED; }
                finally { index.unlock(); }
            }
        }
        index.lock(); try { if (!closing) prepareLocked(); } finally { index.unlock(); }
    }

    /** Only list while the exact epoch incarnation is pinned; the pin is not held over database I/O. */
    List<Ref> records() throws IOException {
        List<Epoch> snapshot;
        index.lock();
        try {
            if (closing) throw new IOException("Journal is closing");
            snapshot = new ArrayList<>(epochs.values().stream()
                    .filter(e -> e.state != State.REMOVING && e.state != State.CREATING).toList());
            snapshot.add(legacy); snapshot.forEach(e -> e.pins++);
        } finally { index.unlock(); }
        List<Ref> result = new ArrayList<>();
        try {
            for (Epoch e : snapshot) try (var paths = Files.list(e.path)) {
                for (Path p : paths.filter(p -> isRecord(p.getFileName().toString())).toList()) result.add(new Ref(e, p));
            }
            return result;
        } finally {
            index.lock(); try { snapshot.forEach(e -> e.pins--); } finally { index.unlock(); }
        }
    }
    Lease acquire(Ref ref) throws IOException {
        Identity node;
        index.lock();
        try {
            if (closing) throw new IOException("Journal is closing");
            Epoch e = ref.epoch();
            if (e != legacy && (epochs.get(e.path) != e || e.state == State.REMOVING)) return null;
            String id = identity(ref.path().getFileName().toString());
            node = identities.get(id);
            if (node == null) { node = new Identity(id, e); identities.put(id, node); }
            if (node.epoch != e) throw new IOException("Split identity observed during replay: " + id);
            node.users++; e.pins++;
        } finally { index.unlock(); }
        if (!node.operation.tryLock()) {
            index.lock();
            try { node.users--; node.epoch.pins--; }
            finally { index.unlock(); }
            return null;
        }
        Lease lease = new Lease(node);
        try {
            if (node.uncertainQuarantine) throw new IOException("Uncertain quarantine requires reconciliation: " + node.id);
            // Attribute I/O failure is not absence. Only ENOENT repairs a stale index entry.
            var attributes = Files.readAttributes(ref.path(), java.nio.file.attribute.BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile()) throw new IOException("Nonregular replay record " + ref.path());
            index.lock();
            try {
                if (node.names.putIfAbsent(ref.path().getFileName().toString(), ref.path()) == null)
                    meters.counter("gateway.usage.journal.index_repairs", "kind", "adopted").increment();
            } finally { index.unlock(); }
            return lease;
        } catch (NoSuchFileException absent) {
            index.lock();
            try { node.names.remove(ref.path().getFileName().toString(), ref.path()); }
            finally { index.unlock(); }
            lease.close(); return null;
        } catch (IOException | RuntimeException failure) {
            lease.close(); throw failure;
        }
    }
    final class Lease implements AutoCloseable {
        final Identity node;
        private boolean released;
        /** An admission queue place taken for this new identity and not yet converted into a permit. */
        private boolean reservation;
        Lease(Identity node) { this(node, false); }
        Lease(Identity node, boolean reservation) { this.node = node; this.reservation = reservation; }
        Path directory() { return node.epoch.path; }
        Path present(String name) { index.lock(); try { return node.names.get(name); } finally { index.unlock(); } }
        void present(String name, Path path) { index.lock(); try { node.names.put(name, path); } finally { index.unlock(); } }
        /** The permit for ONE filesystem unit under this lease; the first converts the admission reservation. Close it
         *  after the unit returned or threw, never before; units never nest. */
        JournalIoLimiter.Permit io(JournalIoLimiter.Kind kind) {
            if (released) throw new IllegalStateException("lease already released");
            boolean reserved = reservation;
            reservation = false;
            return limiter.acquire(kind, reserved);
        }
        void delete(String name) throws IOException {
            if (present(name) == null) return;
            try (var permit = io(JournalIoLimiter.Kind.DELETE)) {
                unlink(name);
                gate.at("beforeDirectoryForce", directory());
                force(directory()); // on error the disk name is already gone; do not restore a false PRESENT state
            }
        }
        /** The unlink half of {@link #delete}, for a caller that has already forced the directory once for a whole unit
         *  (a record replaced together with the intent it settles) and removes the replaced name after that force, so
         *  the replacement is durable before the old name goes. Runs under the caller's permit; never alone. */
        void unlink(String name) throws IOException {
            Path path = present(name);
            if (path == null) return;
            gate.at("beforeUnlink", path);
            try { Files.delete(path); }
            catch (NoSuchFileException absent) { meters.counter("gateway.usage.journal.index_repairs", "kind", "vanished").increment(); }
            index.lock(); try { node.names.remove(name); } finally { index.unlock(); }
        }
        void move(String name, String target) throws IOException {
            Path path = present(name);
            if (path == null) return;
            Path destination = directory().resolve(target);
            try (var permit = io(JournalIoLimiter.Kind.MOVE)) {
                Files.move(path, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                index.lock(); try { node.names.remove(name); node.names.put(target, destination); } finally { index.unlock(); }
                force(directory());
            }
        }
        void quarantine(String name) throws IOException {
            Path source = present(name);
            if (source == null) return;
            Path q = root.resolve("q");
            try (var permit = io(JournalIoLimiter.Kind.QUARANTINE)) {
                if (Files.isSymbolicLink(q)) throw new IOException("Symlink quarantine directory");
                Files.createDirectories(q); force(root);
                Path target = q.resolve(name + "." + UUID.randomUUID() + ".unreadable");
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                // Keep the identity/pin if either fsync fails; no destructive cleanup can follow an uncertain move.
                node.uncertainQuarantine = true;
                gate.at("afterQuarantineRename", target);
                force(q); force(directory());
                node.uncertainQuarantine = false;
                index.lock(); try { node.names.remove(name); } finally { index.unlock(); }
            }
        }
        /**
         * Step 3, B4: archive a REVIEWED held record - the same durable move as {@link #quarantine}, into {@code a/}, under
         * a name that carries the record's sha256 (the archive's manifest is its file names). Moving it out of its epoch
         * releases the epoch slot it pinned; it is never deleted. The caller has already verified the record is held
         * and that its tag was attested since.
         */
        void archive(String name, String targetName) throws IOException {
            Path source = present(name);
            if (source == null) return;
            Path a = root.resolve("a");
            try (var permit = io(JournalIoLimiter.Kind.QUARANTINE)) {
                if (Files.isSymbolicLink(a)) throw new IOException("Symlink archive directory");
                Files.createDirectories(a); force(root);
                Path target = a.resolve(targetName);
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                node.uncertainQuarantine = true;   // keep the identity/pin if either fsync fails, as for quarantine
                force(a); force(directory());
                node.uncertainQuarantine = false;
                index.lock(); try { node.names.remove(name); } finally { index.unlock(); }
            }
        }
        @Override public void close() {
            if (released) return; released = true;
            if (reservation) { reservation = false; limiter.cancelReservation(); }
            node.operation.unlock();
            index.lock();
            try {
                node.users--; node.epoch.pins--;
                if (node.users == 0 && node.names.isEmpty() && !node.uncertainQuarantine) identities.remove(node.id, node);
            } finally { index.unlock(); }
        }
    }
    @Override public void close() throws IOException {
        index.lock(); try { closing = true; limiter.closeAdmissions(); } finally { index.unlock(); }
        maintenance.shutdown();
        try {
            if (!maintenance.awaitTermination(10, TimeUnit.SECONDS))
                throw new IOException("Epoch maintenance still owns filesystem I/O; journal ownership retained");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("Interrupted closing epoch maintenance", e); }
        index.lock();
        try {
            // A permit is only held under a lease, so pins cover it; the permit count is checked as well, directly.
            if (legacy.pins > 0 || epochs.values().stream().anyMatch(e -> e.pins > 0) || limiter.active() > 0)
                throw new IOException("Journal operations still active; ownership retained");
        } finally { index.unlock(); }
    }
}
