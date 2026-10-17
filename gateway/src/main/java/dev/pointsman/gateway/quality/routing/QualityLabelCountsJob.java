package dev.pointsman.gateway.quality.routing;

import dev.pointsman.gateway.quality.QualityEvent;
import dev.pointsman.gateway.quality.QualityEventRepository;
import dev.pointsman.gateway.quality.QualityLabels;
import dev.pointsman.gateway.quality.QualitySource;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.domain.PageRequest;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps the TRUSTED label counts that bounded exploration samples from, per (organization, profile, served model),
 * for each profile's CURRENT rubric. Background only; the request path reads an immutable map.
 *
 * <p>Bounded: one refresh reads at most {@code maxEvents} trusted events (newest first). When the bound is hit the
 * counts are marked truncated and NOT published - exploration then stays off (cost-first decides) rather than
 * sampling from a silently partial history. Counts never cross organizations.
 */
public class QualityLabelCountsJob implements QualityLabelCounts {

    /** One publication: the counts per recorded serving key, and the policy version they were derived under. */
    private record Published(long policyVersion, Map<String, Counts> byServingKey) {
    }

    private final QualityEventRepository events;
    private final QualityPolicySnapshot snapshot;
    private final MeterRegistry meters;
    private final int maxEvents;
    private final AtomicReference<Published> published = new AtomicReference<>();

    public QualityLabelCountsJob(QualityEventRepository events, QualityPolicySnapshot snapshot, MeterRegistry meters,
                                 int maxEvents) {
        this.events = events;
        this.snapshot = snapshot;
        this.meters = meters;
        this.maxEvents = maxEvents;
    }

    @Override
    public Optional<Counts> trusted(Context context) {
        Published p = published.get();
        if (p == null || context == null || context.orgId() == null || context.servingKey() == null
                || p.policyVersion() != context.policyVersion()) {
            return Optional.empty();   // unavailable: exploration stays off, never "zero failures"
        }
        return Optional.of(p.byServingKey().getOrDefault(context.servingKey(), new Counts(0, 0)));
    }

    public void refresh() {
        var loaded = snapshot.current().orElse(null);
        if (loaded == null) {
            published.set(null);
            return;
        }
        Map<String, String[]> rubricByProfile = new HashMap<>();
        loaded.byGroup().values().forEach(ps -> ps.forEach(p ->
                rubricByProfile.put(p.id(), new String[] {p.rubricId(), p.rubricVersion()})));
        if (rubricByProfile.isEmpty()) {
            published.set(new Published(loaded.version(), Map.of()));
            return;
        }
        List<QualityEvent> rows;
        try {
            rows = events.trustedForProfiles(rubricByProfile.keySet(),
                    Set.of(QualitySource.TRUSTED_VALIDATOR, QualitySource.REVIEWED_GOLD), PageRequest.of(0, maxEvents + 1));
        } catch (RuntimeException e) {
            meters.counter("pointsman.quality.counts.refresh_problem", "reason", "store_unavailable").increment();
            return;   // keep what is held
        }
        if (rows.size() > maxEvents) {
            meters.counter("pointsman.quality.counts.refresh_problem", "reason", "truncated").increment();
            published.set(null);   // partial history is not published: exploration stays off
            return;
        }
        Map<String, long[]> acc = new HashMap<>();
        // A7: each label counts under the serving key RECORDED when its decision was served - historical identity from
        // its own provenance, never stamped with today's policy - so a label from another qualification epoch, rubric,
        // model version, registry row or pipeline lands under a key no current request asks for.
        Map<String, String> servingKeyOf = new HashMap<>();
        List<QualityEvent> current = rows.stream().filter(e -> {
            String[] r = rubricByProfile.get(e.getProfileId());
            return r != null && r[0].equals(e.getRubricId()) && r[1].equals(e.getRubricVersion());
        }).toList();
        current.forEach(e -> servingKeyOf.put(e.getDecisionId(), e.getServingKey()));
        Set<String> seen = new HashSet<>();
        for (QualityLabels.Label l : QualityLabels.derive(current)) {
            if (l.namespace() != QualitySource.Namespace.TRUSTED || l.verdict() == QualityLabels.Verdict.CONFLICT
                    || !seen.add(l.decisionId())) {
                continue;
            }
            String key = servingKeyOf.get(l.decisionId());
            if (key == null) {
                continue;   // unknown lineage is never current evidence
            }
            long[] c = acc.computeIfAbsent(key, k -> new long[2]);
            if (l.verdict() == QualityLabels.Verdict.SUCCESS) c[0]++; else c[1]++;
        }
        Map<String, Counts> out = new HashMap<>();
        acc.forEach((k, c) -> out.put(k, new Counts(c[0], c[1])));
        published.set(new Published(loaded.version(), Map.copyOf(out)));
    }
}
