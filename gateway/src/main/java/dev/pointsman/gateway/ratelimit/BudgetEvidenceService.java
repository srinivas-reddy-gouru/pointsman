package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import dev.pointsman.gateway.tenancy.SettlementReservation;
import dev.pointsman.gateway.tenancy.UsageJournal;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * STEP 3, B3 (P6): WHAT THE GATEWAY'S OWN DURABLE EVIDENCE SAYS EACH COUNTER OF A TAG SHOULD HOLD - the report an
 * operator reads before attesting, and the floor {@link BudgetAttestationService#attest} refuses to go below.
 *
 * <p>Per cost counter key of the tag's CURRENT generation G (contract section 2, STEP-03-RECOVERY-CONTRACT.md):
 * <pre>
 *   expected = init + settled + held + outstanding + uncertain in [0, reserved]
 * </pre>
 * <ul>
 *   <li>{@code init}: the generation's {@code budget_counter_init} row; with none, 0 where the engine itself would start
 *       the counter at zero (generation 1, or a bucket that began at or after the generation became trusted - the
 *       rule of {@link BudgetTrustStore.Trust#initFor}); otherwise UNKNOWN. Older generations are never added: an
 *       attestation already covers everything before it.</li>
 *   <li>{@code settled}: the counter's {@code usage_charges} of generation G (the request's full charge, once).</li>
 *   <li>{@code held}: journal records EVIDENCE_HELD naming the counter that no attestation has yet included for it
 *       ({@code budget_held_inclusion}, V64) - a settlement whose rows the restored database lost, so it can never also
 *       be in {@code settled}. Inclusion, not generation numbers, decides: a restore can roll a tag back and a later
 *       attestation can reissue a generation number a record already carries. ARCHIVED records count too (review
 *       49, F4): read-only from the journal's archive, when a restore to before their attestation lost the inclusion;
 *       a corrupt or conflicting archive is reported ({@code archiveProblems}) and refuses attestation. The V64
 *       comment's "the record counts again" holds only while the archive stays on the journal volume.</li>
 *   <li>{@code outstanding}: ADMITTED reservations of G (reserved, not yet settled) - including a crash-orphaned one
 *       the resolver marked {@code reserve_unresolved:interrupted_*}: its hold stays in the floor, and the report lists
 *       it individually ({@link Unresolved}, with every other unresolved row of the tag).</li>
 *   <li>{@code uncertain}: PREPARED or UNKNOWN reservations of G, and RELEASED ones whose release is pending or
 *       unresolved: the reserve may or may not hold on the counter.</li>
 *   <li>{@code deferred}: SETTLED rows whose Redis adjustment is OWED, APPLYING or PRESERVED. Informational: the actual is
 *       in {@code settled} already; it says the Redis value still reflects the reservation.</li>
 *   <li>{@code redis}: the live counter, information only, never a bound.</li>
 * </ul>
 * {@code attestation_floor} is what an attestation may not go below: the lower bound when known, else
 * {@code settled + held + outstanding} (init is never negative, so that much is proven even when init is not).
 * Each counter is computed from its own rows and never summed with another (an org cap's counter already holds every
 * key's request). Status EXACT (init known, nothing uncertain), BOUNDED (uncertain rows), UNKNOWN (init unknown, or the
 * manifest that records reservations is off). Under an open recovery boundary the report says the backup gap - spend
 * acknowledged after the backup and lost with it - is NOT observable: a lower bound is a floor, never a completeness
 * proof. Read-only; it takes no lock and changes nothing.
 */
@Service
public class BudgetEvidenceService {

    public enum Status { EXACT, BOUNDED, UNKNOWN }

    /** One counter's evidence. Amounts in micros; {@code null} = not known. */
    public record Counter(String counterKey, String bucketId, Long init, String initBasis, long settled, int settledCount,
                          long held, int heldCount, long outstanding, int outstandingCount, long uncertain,
                          int uncertainCount, long deferredDelta, int deferredCount, int legacyUnresolvedCount, Long redis,
                          Long lowerBound, Long upperBound, Status status, String note, List<HeldRef> heldRecords,
                          long attestationFloor) { }

    /** A held record counted in a counter's floor; an attestation of that counter records its inclusion. {@code
     *  archived}: read from the journal's archive (review 49, F4) - archived earlier, its inclusion since lost. */
    public record HeldRef(String eventId, long costMicros, String sha256, long generation, boolean archived) { }

    /** {@code archiveProblems}: archived held records that are corrupt or conflicting (review 49, F4). While any exists
     *  the evidence is not complete and an attestation is refused. */
    public record Report(String tag, long generation, String state, String fenceReason, String trustedAt,
                         boolean manifestEnabled, boolean journalEnabled, int openBoundaries, String backupGap,
                         List<Counter> counters, List<String> archiveProblems, Unresolved unresolvedReservations) { }

    /** At most this many unresolved reservations are listed per report; {@link Unresolved#total} counts them all. */
    public static final int UNRESOLVED_LIST_LIMIT = 100;

    /**
     * The tag's unresolved reservation rows (crash-orphaned ADMITTED holds, lost-reply UNKNOWN/PREPARED rows, releases
     * whose outcome is unknown): marked {@code reserve_unresolved:*} by the resolver and not superseded by an
     * attestation (generation at or above the current one) - exactly what {@code pointsman_budget_reservation_unresolved}
     * counts for this tag. {@code total} is the full count, {@code items} the oldest {@code limit} of them.
     */
    public record Unresolved(long total, int limit, List<UnresolvedReservation> items) { }

    /**
     * One unresolved reservation, per counter. {@code reservedMicros} is what the reserve HOLDS on the counter, not a
     * maximum of what the provider may have billed. {@code reason} is the resolver's word ({@code interrupted_dispatched},
     * {@code interrupted_no_dispatch_record}, {@code dispatched}, {@code marker_expired}, ...). {@code dispatches} and
     * {@code dispatchOutcomes} are read now from provider_dispatches (OBSERVED, ESTIMATED, ERROR_RESPONSE, UNKNOWN):
     * zero dispatches is missing evidence, not proof nothing was sent.
     */
    public record UnresolvedReservation(String requestId, String counterKey, long generation, String state,
                                        long reservedMicros, String reason, String createdAt, int dispatches,
                                        List<String> dispatchOutcomes) { }

    private final JdbcTemplate jdbc;
    private final ObjectProvider<ReservationManifest> manifest;
    private final ObjectProvider<UsageJournal> journal;
    private final ObjectProvider<RedisScriptExecutor> redis;
    private final ObjectProvider<dev.pointsman.gateway.tenancy.AdminAuditor> auditor;

    public BudgetEvidenceService(JdbcTemplate jdbc, ObjectProvider<ReservationManifest> manifest,
                                 ObjectProvider<UsageJournal> journal, ObjectProvider<RedisScriptExecutor> redis,
                                 ObjectProvider<dev.pointsman.gateway.tenancy.AdminAuditor> auditor,
                                 io.micrometer.core.instrument.MeterRegistry meters) {
        this.auditor = auditor;
        // B4 (P5): the alert BudgetTagFenced fires on this and RESOLVES when the last held tag is attested (a counter of
        // fence events would resolve on a timer instead). -1 = the count could not be read.
        io.micrometer.core.instrument.Gauge.builder("pointsman.budget.tags_not_trusted", notTrusted,
                        java.util.concurrent.atomic.AtomicLong::get)
                .description("Budget tags FENCED or RECOVERING (refusing budgeted requests until attested); -1 unreadable")
                .register(meters);
        // review 49, F4: archived held evidence an attestation no longer covers (its inclusion lost to an older restore),
        // and archive files that cannot be trusted. BudgetEvidenceHeld fires on either. -1 = could not be read.
        io.micrometer.core.instrument.Gauge.builder("pointsman.budget.evidence.archived_unincluded", archivedUnincluded,
                        java.util.concurrent.atomic.AtomicLong::get)
                .description("Archived held settlement records not included by any attestation for every counter they name")
                .register(meters);
        io.micrometer.core.instrument.Gauge.builder("pointsman.budget.evidence.archive_problems", archiveProblems,
                        java.util.concurrent.atomic.AtomicLong::get)
                .description("Corrupt or conflicting files in the journal's archive of held settlement evidence")
                .register(meters);
        this.jdbc = jdbc;
        this.manifest = manifest;
        this.journal = journal;
        this.redis = redis;
    }

    /** The report for the tag at its current generation; {@link java.util.NoSuchElementException} when it has no trust. */
    public Report report(String tag) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select generation, state, fence_reason, trusted_at from budget_trust where tag = ?", tag);
        if (rows.isEmpty()) {
            throw new java.util.NoSuchElementException("no budget trust for tag " + tag);
        }
        Map<String, Object> trust = rows.get(0);
        long generation = ((Number) trust.get("generation")).longValue();
        long trustedAt = JdbcBudgetTrustStore.millis(trust.get("trusted_at"), Long.MAX_VALUE);
        return compute(tag, generation, (String) trust.get("state"), (String) trust.get("fence_reason"), trustedAt,
                trustedAt == Long.MAX_VALUE ? null : java.time.Instant.ofEpochMilli(trustedAt).toString(), true);
    }

    /** The counters at generation G with the tag's trust row already read (and locked) by the caller: the attestation's
     *  floor check. Redis is not read - it is never a bound. */
    Map<String, Counter> countersFor(String tag, long generation, long trustedAtMillis) {
        Map<String, Counter> out = new TreeMap<>();
        for (Counter c : compute(tag, generation, null, null, trustedAtMillis, null, false).counters()) {
            out.put(c.counterKey(), c);
        }
        return out;
    }

    private static final class Acc {
        String bucketId;
        Long init;
        String basis;
        long settled; int settledCount;
        long held; int heldCount;
        long outstanding; int outstandingCount;
        long uncertain; int uncertainCount;
        long deferredDelta; int deferredCount;
        int legacyUnresolved;
        long bucketStart = Long.MAX_VALUE;   // the earliest period start any evidence names; MAX = none seen
        Long redis;
        final List<HeldRef> heldRefs = new ArrayList<>();
    }

    private Report compute(String tag, long generation, String state, String fenceReason, long trustedAtMillis,
                           String trustedAtText, boolean readRedis) {
        String prefix = "{" + tag + "}:" + LimitRuleEngine.KEY_PREFIX;
        Map<String, Acc> counters = new TreeMap<>();
        java.util.function.Function<String, Acc> at = key -> counters.computeIfAbsent(key, k -> {
            Acc a = new Acc(); a.bucketId = k.substring(k.lastIndexOf(':') + 1); return a;
        });
        for (Map<String, Object> r : jdbc.queryForList("select counter_key, initial_micros, basis from budget_counter_init "
                + "where tag = ? and generation = ?", tag, generation)) {
            Acc a = at.apply((String) r.get("counter_key"));
            a.init = ((Number) r.get("initial_micros")).longValue();
            a.basis = (String) r.get("basis");
        }
        ReservationManifest m = manifest.getIfAvailable();
        boolean manifestOn = m != null && m.enabled();   // an enabled manifest created its tables at construction
        if (manifestOn) {
            // a prefix compare, not LIKE: a tag may contain '_' or '%' (left() is portable; starts_with is not)
            for (Map<String, Object> r : jdbc.queryForList("select counter_key, state, apply_state, apply_status,"
                    + " reserved_micros, apply_delta_micros, period_start from counter_reservation"
                    + " where left(counter_key, ?) = ? and generation = ?", prefix.length(), prefix, generation)) {
                Acc a = at.apply((String) r.get("counter_key"));
                a.bucketStart = Math.min(a.bucketStart, JdbcBudgetTrustStore.millis(r.get("period_start"), Long.MAX_VALUE));
                long reserved = ((Number) r.get("reserved_micros")).longValue();
                String rowState = (String) r.get("state");
                String applyState = (String) r.get("apply_state");
                String applyStatus = (String) r.get("apply_status");
                switch (rowState) {
                    case "ADMITTED" -> { a.outstanding += reserved; a.outstandingCount++; }
                    case "PREPARED", "UNKNOWN" -> { a.uncertain += reserved; a.uncertainCount++; }
                    case "RELEASED" -> {
                        if (ReservationManifest.RELEASE_PENDING.equals(applyStatus)
                                || (applyStatus != null && applyStatus.startsWith("reserve_unresolved:"))) {
                            a.uncertain += reserved; a.uncertainCount++;
                        }
                    }
                    case "SETTLED" -> {
                        if ("OWED".equals(applyState) || "APPLYING".equals(applyState) || "PRESERVED".equals(applyState)) {
                            Number delta = (Number) r.get("apply_delta_micros");
                            a.deferredDelta += delta == null ? 0 : delta.longValue();
                            a.deferredCount++;
                        } else if ("LEGACY_UNKNOWN".equals(applyState) || "LEGACY_NOT_APPLIED".equals(applyState)
                                || "LEGACY_FENCED".equals(applyState)) {
                            a.legacyUnresolved++;
                        }
                    }
                    default -> { }   // REFUSED: never held the counter
                }
            }
            for (Map<String, Object> r : jdbc.queryForList("select counter_key, sum(micros) as micros, count(*) as n"
                    + " from usage_charges where left(counter_key, ?) = ? and generation = ? group by counter_key",
                    prefix.length(), prefix, generation)) {
                Acc a = at.apply((String) r.get("counter_key"));
                a.settled = ((Number) r.get("micros")).longValue();
                a.settledCount = ((Number) r.get("n")).intValue();
            }
        }
        UsageJournal j = journal.getIfAvailable();
        boolean journalOn = j != null && j.enabled();
        List<String> problems = List.of();
        if (journalOn) {
            java.util.Set<String> included = included(tag);
            // review 49, F4: the archive is evidence too. A record archived after an attestation included it is not
            // counted while that inclusion exists; a database restored to before the attestation has lost the
            // inclusion, and the archived record counts again - once, read-only, never replayed.
            UsageJournal.ArchivedScan archive = j.archivedHeld();
            problems = archive.problems();
            List<UsageJournal.HeldRecord> evidence = new ArrayList<>(j.heldRecords());
            evidence.addAll(archive.records());
            java.util.Set<String> live = new java.util.HashSet<>();
            for (UsageJournal.HeldRecord h : j.heldRecords()) live.add(h.eventId().toString());
            java.util.Set<String> counted = new java.util.HashSet<>();
            for (UsageJournal.HeldRecord h : evidence) {
                if (!tag.equals(h.settlement().tag)) continue;
                boolean archived = !live.contains(h.eventId().toString());
                for (SettlementReservation.Counter c : h.settlement().counters) {
                    // an attestation that included it for this counter already carries it in its balance
                    if (c.counterKey == null || included.contains(h.eventId() + "|" + c.counterKey)) continue;
                    if (!counted.add(h.eventId() + "|" + c.counterKey)) continue;   // once per (record, counter)
                    Acc a = at.apply(c.counterKey);
                    a.held += h.costMicros(); a.heldCount++;
                    a.heldRefs.add(new HeldRef(h.eventId().toString(), h.costMicros(), h.sha256(), h.settlement().generation,
                            archived));
                    a.bucketStart = Math.min(a.bucketStart, c.periodStartMs);
                }
            }
        }
        RedisScriptExecutor executor = readRedis ? redis.getIfAvailable() : null;
        boolean redisRead = false;
        if (executor != null) {
            try {
                // the fence's own registry of the tag's live cost counters, not a key scan (rate-window and marker keys
                // share the prefix)
                for (String key : executor.members(LimitRuleEngine.countersKey(tag))) {
                    if (key.startsWith(prefix)) at.apply(key);
                }
                for (Map.Entry<String, Acc> e : counters.entrySet()) {
                    String value = executor.get(e.getKey());
                    e.getValue().redis = value == null ? null : Long.parseLong(value);
                }
                redisRead = true;
            } catch (RuntimeException unreachable) {
                // information only: the report stands without it
            }
        }
        List<Counter> out = new ArrayList<>();
        for (Map.Entry<String, Acc> e : counters.entrySet()) {
            Acc a = e.getValue();
            Long init = a.init;
            String basis = a.basis;
            String note = null;
            if (init == null) {
                if (generation == 1) {
                    init = 0L; basis = "z";   // generation 1: every counter present at installation was adopted
                } else if (a.bucketStart != Long.MAX_VALUE && a.bucketStart >= trustedAtMillis) {
                    init = 0L; basis = "z";   // the bucket began after G was trusted: nothing from before it
                } else {
                    note = a.bucketStart == Long.MAX_VALUE
                            ? "no init and no evidence naming its period: the counter fences if used"
                            : "the bucket began before generation " + generation + " was trusted and has no init";
                }
            }
            Status status;
            Long lower = null;
            Long upper = null;
            if (!manifestOn) {
                status = Status.UNKNOWN;
                note = "the reservation manifest is off: no per-reservation evidence";
            } else if (init == null) {
                status = Status.UNKNOWN;
            } else {
                lower = Math.addExact(Math.addExact(Math.addExact(init, a.settled), a.held), a.outstanding);
                upper = Math.addExact(lower, a.uncertain);
                status = a.uncertainCount > 0 ? Status.BOUNDED : Status.EXACT;
            }
            if (!journalOn && note == null) {
                note = "the usage journal is off: held settlements cannot be seen";
            }
            out.add(new Counter(e.getKey(), a.bucketId, init, basis, a.settled, a.settledCount, a.held, a.heldCount,
                    a.outstanding, a.outstandingCount, a.uncertain, a.uncertainCount, a.deferredDelta, a.deferredCount,
                    a.legacyUnresolved, redisRead ? a.redis : null, lower, upper, status, note, List.copyOf(a.heldRefs),
                    // init is never negative, so settled + held + outstanding bounds the counter even when init is
                    // UNKNOWN: the floor an attestation is held to is the full lower bound when known, else that part
                    lower != null ? lower : Math.addExact(Math.addExact(a.settled, a.held), a.outstanding)));
        }
        int open = jdbc.queryForObject("select count(*) from budget_recovery_boundary where closed_at is null", Integer.class);
        String gap = open > 0
                ? "not observable: spend acknowledged after the restored backup exists only outside this database "
                + "(a retained counter store, the journal, provider usage); a lower bound here is a floor, never complete"
                : "none recorded: no open recovery boundary";
        return new Report(tag, generation, state, fenceReason, trustedAtText, manifestOn, journalOn, open, gap, out,
                List.copyOf(problems), manifestOn && readRedis ? unresolved(prefix, generation) : null);
    }

    private static final String UNRESOLVED_WHERE = " from counter_reservation cr where left(cr.counter_key, ?) = ?"
            + " and cr.apply_status like 'reserve_unresolved:%' and cr.state in ('UNKNOWN', 'PREPARED', 'RELEASED', 'ADMITTED')"
            + " and cr.generation >= ?";

    /** The report's list of unresolved reservations (the attestation's floor check does not need it). */
    private Unresolved unresolved(String prefix, long generation) {
        Long total = jdbc.queryForObject("select count(*)" + UNRESOLVED_WHERE, Long.class, prefix.length(), prefix, generation);
        List<UnresolvedReservation> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("select cr.request_id, cr.counter_key, cr.generation, cr.state,"
                + " cr.reserved_micros, cr.apply_status, cr.created_at,"
                + " (select count(*) from provider_dispatches d where d.request_id = cr.request_id) as dispatches,"
                + " (select string_agg(distinct d.outcome, ',' order by d.outcome) from provider_dispatches d"
                + " where d.request_id = cr.request_id) as outcomes"
                + UNRESOLVED_WHERE + " order by cr.created_at, cr.counter_reservation_id limit ?",
                prefix.length(), prefix, generation, UNRESOLVED_LIST_LIMIT)) {
            String status = (String) r.get("apply_status");
            String outcomes = (String) r.get("outcomes");
            items.add(new UnresolvedReservation(String.valueOf(r.get("request_id")), (String) r.get("counter_key"),
                    ((Number) r.get("generation")).longValue(), (String) r.get("state"),
                    ((Number) r.get("reserved_micros")).longValue(), status.substring("reserve_unresolved:".length()),
                    java.time.Instant.ofEpochMilli(JdbcBudgetTrustStore.millis(r.get("created_at"), 0L)).toString(),
                    ((Number) r.get("dispatches")).intValue(), outcomes == null ? List.of() : List.of(outcomes.split(","))));
        }
        return new Unresolved(total == null ? 0 : total, UNRESOLVED_LIST_LIMIT, List.copyOf(items));
    }

    // ── B4 (P3): held evidence, listed and archived ──────────────────────────────────────────────────────────────

    /** One held record as the operator sees it: archivable once every counter it names is included. {@code archived}:
     *  already in the journal's archive but not (or no longer) included for every counter - after a restore to before
     *  the attestation that included it (review 49, F4). Re-including it is attestation; it is never re-archived. */
    public record Held(String eventId, String tag, long generation, long costMicros, String sha256,
                       List<String> counters, List<String> includedFor, boolean archivable, boolean archived) { }

    public record Archived(String eventId, String outcome, String sha256) { }

    public List<Held> held() {
        UsageJournal j = journal.getIfAvailable();
        List<Held> out = new ArrayList<>();
        if (j == null || !j.enabled()) return out;
        for (UsageJournal.HeldRecord h : j.heldRecords()) {
            List<String> keys = h.settlement().counters.stream().map(c -> c.counterKey).toList();
            List<String> includedFor = includedFor(h.eventId());
            out.add(new Held(h.eventId().toString(), h.settlement().tag, h.settlement().generation, h.costMicros(),
                    h.sha256(), keys, includedFor, includedFor.containsAll(keys), false));
        }
        for (UsageJournal.HeldRecord h : j.archivedHeld().records()) {
            List<String> keys = h.settlement().counters.stream().map(c -> c.counterKey).toList();
            List<String> includedFor = includedFor(h.eventId());
            if (includedFor.containsAll(keys)) continue;   // resolved: carried by an attestation
            out.add(new Held(h.eventId().toString(), h.settlement().tag, h.settlement().generation, h.costMicros(),
                    h.sha256(), keys, includedFor, false, true));
        }
        return out;
    }

    /**
     * Archive one reviewed held record. Refused (IllegalStateException) until an attestation included it for EVERY
     * counter it names ({@code budget_held_inclusion}) - before that the record is the only evidence a balance still
     * needs. Idempotent: a repeat answers ALREADY_ARCHIVED. Audited with the record's sha256.
     */
    public Archived archive(java.util.UUID eventId, String evidenceRef) {
        if (evidenceRef == null || evidenceRef.isBlank()) {
            throw new IllegalArgumentException("evidence_ref is required: name the attestation that included this record");
        }
        UsageJournal j = journal.getIfAvailable();
        if (j == null || !j.enabled()) {
            throw new java.util.NoSuchElementException("the usage journal is off: nothing is held");
        }
        UsageJournal.HeldRecord record = j.heldRecords().stream().filter(h -> h.eventId().equals(eventId)).findFirst()
                .orElse(null);
        if (record == null) {
            UsageJournal.Archive repeat = j.archiveHeld(eventId);   // NOT_HELD or ALREADY_ARCHIVED; moves nothing
            if (repeat == UsageJournal.Archive.ALREADY_ARCHIVED) return new Archived(eventId.toString(), repeat.name(), null);
            throw new java.util.NoSuchElementException("event " + eventId + " is not a held record");
        }
        List<String> keys = record.settlement().counters.stream().map(c -> c.counterKey).toList();
        List<String> includedFor = includedFor(eventId);
        if (!includedFor.containsAll(keys)) {
            List<String> missing = keys.stream().filter(k -> !includedFor.contains(k)).toList();
            throw new IllegalStateException("held record " + eventId + " is not yet included by an attestation for "
                    + missing + ": attest the tag including it (its balance needs this record) before archiving");
        }
        UsageJournal.Archive outcome = j.archiveHeld(eventId);
        dev.pointsman.gateway.tenancy.AdminAuditor a = auditor.getIfAvailable();
        if (a != null && outcome == UsageJournal.Archive.ARCHIVED) {
            a.record("budget.held.archive", "budget_tag", record.settlement().tag, Map.of("event_id", eventId.toString(),
                    "sha256", record.sha256(), "cost_micros", record.costMicros(), "record_generation",
                    record.settlement().generation, "counters", keys.size(), "evidence_ref", evidenceRef));
        }
        return new Archived(eventId.toString(), outcome.name(), record.sha256());
    }

    private final java.util.concurrent.atomic.AtomicLong notTrusted = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong archivedUnincluded = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong archiveProblems = new java.util.concurrent.atomic.AtomicLong();

    /** Refresh the not-trusted and archived-evidence gauges on the store checks' cadence. */
    @org.springframework.scheduling.annotation.Scheduled(initialDelayString = "0",
            fixedDelayString = "${pointsman.budget.fence.store-check-ms:60000}")
    public void refreshNotTrusted() {
        try {
            notTrusted.set(jdbc.queryForObject("select count(*) from budget_trust where state <> 'TRUSTED'", Long.class));
        } catch (RuntimeException unreadable) {
            notTrusted.set(-1);
        }
        UsageJournal j = journal.getIfAvailable();
        if (j == null || !j.enabled()) {
            archivedUnincluded.set(0);
            archiveProblems.set(0);
            return;
        }
        try {
            UsageJournal.ArchivedScan scan = j.archivedHeld();
            archiveProblems.set(scan.problems().size());
            long n = 0;
            for (UsageJournal.HeldRecord h : scan.records()) {
                List<String> keys = h.settlement().counters.stream().map(c -> c.counterKey).toList();
                if (!includedFor(h.eventId()).containsAll(keys)) n++;
            }
            archivedUnincluded.set(n);
        } catch (RuntimeException unreadable) {
            archivedUnincluded.set(-1);
            archiveProblems.set(-1);
        }
    }

    long archivedUnincludedGauge() {
        return archivedUnincluded.get();
    }

    long archiveProblemsGauge() {
        return archiveProblems.get();
    }

    /** The archive's problems, for the attestation's refusal. */
    List<String> archiveProblems() {
        UsageJournal j = journal.getIfAvailable();
        return j == null || !j.enabled() ? List.of() : j.archivedHeld().problems();
    }

    long notTrustedGauge() {
        return notTrusted.get();
    }

    private java.util.Set<String> included(String tag) {
        java.util.Set<String> out = new java.util.HashSet<>();
        jdbc.query("select event_id, counter_key from budget_held_inclusion where tag = ?",
                rs -> { out.add(rs.getObject(1) + "|" + rs.getString(2)); }, tag);
        return out;
    }

    private List<String> includedFor(java.util.UUID eventId) {
        return jdbc.queryForList("select distinct counter_key from budget_held_inclusion where event_id = ?", String.class,
                eventId);
    }

}
