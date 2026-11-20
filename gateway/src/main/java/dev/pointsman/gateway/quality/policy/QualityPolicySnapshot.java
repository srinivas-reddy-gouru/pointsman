package dev.pointsman.gateway.quality.policy;

import dev.pointsman.gateway.quality.EvidenceKeys;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The in-memory, immutable quality policy the request path reads. Refreshed in the BACKGROUND from the active
 * Postgres row (a scheduled reload and the control-plane change channel); {@link #current()} is a volatile read and
 * never touches the database.
 *
 * <h2>Failure behaviour (all counted, all state-change-loud)</h2>
 * <ul>
 *   <li>Database unreachable: keep the last valid snapshot. Its own {@code expires_at} still applies, so a long
 *       outage ends in the declared baseline state, never in stale qualification.</li>
 *   <li>Unknown schema or invalid document: REJECTED, the previous snapshot stays.</li>
 *   <li>A version older than the one held: ignored (out-of-order delivery cannot roll the policy back).</li>
 *   <li>Never loaded: {@link #current()} is empty; the strategy refuses rather than guessing a baseline.</li>
 * </ul>
 */
public class QualityPolicySnapshot {

    private static final Logger log = LoggerFactory.getLogger(QualityPolicySnapshot.class);

    /** A profile, compiled for the request path. Every collection is immutable. */
    public record RuntimeProfile(String id, String group, boolean defaultForGroup, String rubricId,
                                 String rubricVersion, List<String> baselineChain, Set<UUID> orgs,
                                 boolean hintsTrusted, Set<String> hintTaskTypes, String taskSource,
                                 String classifier, double epsilon, Map<String, QualifiedModel> qualified,
                                 String profileDigest, String selection, Double feedbackFloor) {
        /** True when the profile chooses among its qualified models with the bandit (opt-in). */
        public boolean banditSelection() {
            return QualityPolicyDocument.Profile.SELECTION_BANDIT.equals(selection);
        }

        public boolean costSelection() {
            return QualityPolicyDocument.Profile.SELECTION_COST.equals(selection);
        }

        public boolean appliesTo(UUID org) {
            return orgs.isEmpty() || (org != null && orgs.contains(org));
        }
    }

    public record QualifiedModel(String model, String modelVersion, String registryDigest, Instant evidenceExpiresAt,
                                 String epochId, String pipelineDigest, String baselineDigest) {
    }

    public record Loaded(long version, Instant expiresAt, String documentSha256, Map<String, List<RuntimeProfile>> byGroup,
                         Instant loadedAt) {
        public boolean expired(Instant now) {
            return now.isAfter(expiresAt);
        }
    }

    private final AtomicReference<Loaded> current = new AtomicReference<>();
    private final QualityPolicyVersionRepository versions;
    private final QualityProperties props;
    private final MeterRegistry meters;
    private volatile String lastProblem;

    public QualityPolicySnapshot(QualityPolicyVersionRepository versions, QualityProperties props, MeterRegistry meters) {
        this.versions = versions;
        this.props = props;
        this.meters = meters;
        if (meters != null) {
            io.micrometer.core.instrument.Gauge.builder("pointsman.quality.policy.version",
                    current, ref -> ref.get() == null ? -1 : ref.get().version())
                    .description("Active quality policy version held in memory (-1 = none loaded)")
                    .register(meters);
        }
    }

    public Optional<Loaded> current() {
        return Optional.ofNullable(current.get());
    }

    public String lastProblem() {
        return lastProblem;
    }

    /** Background reload. Never throws: a failure keeps what is held and is counted. */
    public void refresh() {
        try {
            versions.findFirstByStatusOrderByVersionDesc(QualityPolicyVersion.Status.ACTIVE)
                    .ifPresentOrElse(this::install, () -> problem("no_active_version", null));
        } catch (RuntimeException e) {
            problem("store_unavailable", e);
        }
    }

    /** Install one stored version (also used right after a local promotion). */
    public synchronized boolean install(QualityPolicyVersion row) {
        Loaded held = current.get();
        if (held != null && row.getVersion() < held.version()) {
            count("out_of_order");
            return false;
        }
        if (held != null && row.getVersion() == held.version()) {
            return true;
        }
        Loaded compiled;
        try {
            if (row.getDocument().length() > props.maxPolicyBytes()) {
                throw new IllegalArgumentException("document exceeds max-policy-bytes");
            }
            QualityPolicyDocument doc = QualityEpochService.parse(row.getDocument(), QualityPolicyDocument.class,
                    "policy_malformed");
            compiled = compile(row.getVersion(), row.getDocumentSha256(), doc);
        } catch (RuntimeException e) {
            problem("rejected_document", e);
            return false;
        }
        current.set(compiled);
        lastProblem = null;
        log.info("[quality] installed policy version {} ({} group(s)), expires {}", compiled.version(),
                compiled.byGroup().size(), compiled.expiresAt());
        return true;
    }

    /** Compiles a document for the request path; throws on anything the snapshot must not serve. */
    public static Loaded compile(long version, String sha, QualityPolicyDocument doc) {
        if (doc == null || !QualityPolicyDocument.SCHEMA.equals(doc.schema())) {
            throw new IllegalArgumentException("unknown policy schema " + (doc == null ? null : doc.schema()));
        }
        if (doc.expiresAt() == null) {
            throw new IllegalArgumentException("expires_at is required");
        }
        Map<String, List<RuntimeProfile>> byGroup = new LinkedHashMap<>();
        for (QualityPolicyDocument.Profile p : doc.profiles() == null ? List.<QualityPolicyDocument.Profile>of() : doc.profiles()) {
            List<String> chain = new ArrayList<>();
            chain.add(p.baseline());
            if (p.baselineFallbacks() != null) chain.addAll(p.baselineFallbacks());
            Set<UUID> orgs = new HashSet<>();
            if (p.orgs() != null) p.orgs().forEach(o -> orgs.add(UUID.fromString(o)));
            Map<String, QualifiedModel> qualified = new LinkedHashMap<>();
            if (p.qualified() != null) {
                for (QualityPolicyDocument.Qualified q : p.qualified()) {
                    if (q.registryDigest() == null || q.evidenceExpiresAt() == null) {
                        throw new IllegalArgumentException("qualified entry " + q.model() + " lacks its server-bound evidence");
                    }
                    qualified.put(q.model(), new QualifiedModel(q.model(), q.modelVersion(), q.registryDigest(),
                            q.evidenceExpiresAt(), q.epochId(), q.pipelineDigest(), q.baselineDigest()));
                }
            }
            boolean trusted = p.hints() != null && "caller".equals(p.hints().trust());
            Set<String> hintTypes = p.hints() == null || p.hints().taskTypes() == null ? Set.of() : Set.copyOf(p.hints().taskTypes());
            String taskSource = p.pipeline() == null || p.pipeline().taskSource() == null ? "group_default" : p.pipeline().taskSource();
            String classifier = p.pipeline() == null ? null : p.pipeline().classifier();
            double eps = p.exploration() == null || p.exploration().epsilon() == null ? 0.0 : p.exploration().epsilon();
            String digest = EvidenceKeys.sha256("profile-digest/v1", QualityEpochService.canonical(p));
            byGroup.computeIfAbsent(p.group(), g -> new ArrayList<>()).add(new RuntimeProfile(p.id(), p.group(),
                    Boolean.TRUE.equals(p.defaultForGroup()), p.rubric().id(), p.rubric().version(), List.copyOf(chain),
                    Set.copyOf(orgs), trusted, hintTypes, taskSource, classifier, eps, Map.copyOf(qualified), digest,
                    p.selection() == null ? QualityPolicyDocument.Profile.SELECTION_CHEAPEST : p.selection(),
                    p.feedbackFloor()));
        }
        Map<String, List<RuntimeProfile>> frozen = new LinkedHashMap<>();
        byGroup.forEach((g, ps) -> frozen.put(g, List.copyOf(ps)));
        return new Loaded(version, doc.expiresAt(), sha, Map.copyOf(frozen), Instant.now());
    }

    private void problem(String reason, RuntimeException e) {
        boolean changed = !reason.equals(lastProblem);
        lastProblem = reason;
        count(reason);
        if (changed) {
            if (e == null) {
                log.info("[quality] policy snapshot: {} (holding version {})", reason,
                        current.get() == null ? "none" : current.get().version());
            } else {
                log.warn("[quality] policy snapshot: {} - {} (holding version {})", reason, e.getMessage(),
                        current.get() == null ? "none" : current.get().version());
            }
        }
    }

    private void count(String reason) {
        if (meters != null) {
            meters.counter("pointsman.quality.policy.refresh_problem", "reason", reason).increment();
        }
    }
}
