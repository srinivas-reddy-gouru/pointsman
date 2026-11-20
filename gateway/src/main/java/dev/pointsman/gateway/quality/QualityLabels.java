package dev.pointsman.gateway.quality;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Derives labels from RAW events, deterministically: the same events in any order give the same labels. This is
 * the replay function - a restart, a second instance or an audit recomputes state from the append-only rows and
 * gets the same answer.
 *
 * <h2>Rules (versioned: {@link #RULES})</h2>
 * <ol>
 *   <li>Per assessment identity {@code (source, source_identity, external_id)} only the HIGHEST revision counts.
 *       A correction is a revision, never a second sample.</li>
 *   <li>Per decision, rubric and namespace, assessments with outcome {@code unknown} contribute nothing.</li>
 *   <li>Inside the trusted namespace the highest PRECEDENCE present decides ({@code reviewed_gold} over
 *       {@code trusted_validator}). Disagreement at that precedence is a CONFLICT: no label, kept visible.
 *       Lower-precedence disagreement is recorded as {@code overridden}, also visible.</li>
 *   <li>One decision yields AT MOST ONE label per namespace, however many sources examined it.</li>
 *   <li>Namespaces never mix. Proxy (judge) and voluntary labels are derived by the same rules and reported
 *       separately; neither can ever reach the trusted counts.</li>
 * </ol>
 */
public final class QualityLabels {

    public static final String RULES = "pointsman.quality-labels/v1";

    private QualityLabels() {
    }

    public enum Verdict { SUCCESS, FAILURE, CONFLICT }

    /** One decision's derived label in one namespace. */
    public record Label(String decisionId, String rubricId, String rubricVersion, QualitySource.Namespace namespace,
                        String servedModel, Verdict verdict, boolean severe, int assessments, boolean overridden,
                        QualityEvent.Lane lane, Double inclusionProbability) {
    }

    /** Independent counts. {@code independent} = successes + failures: conflicts and unknowns are not samples. */
    public record Counts(long successes, long failures, long severe, long conflicts, long overridden) {
        public long independent() {
            return successes + failures;
        }

        public static final Counts EMPTY = new Counts(0, 0, 0, 0, 0);
    }

    public static List<Label> derive(List<QualityEvent> events) {
        // 1. latest revision per assessment identity
        Map<String, QualityEvent> latest = new LinkedHashMap<>();
        events.stream()
                .sorted(Comparator.comparing(QualityEvent::getDecisionId)
                        .thenComparing(e -> e.getSource().name())
                        .thenComparing(QualityEvent::getSourceIdentity)
                        .thenComparing(QualityEvent::getExternalId)
                        .thenComparingLong(QualityEvent::getRevision))
                .forEach(e -> latest.merge(identity(e), e,
                        (a, b) -> b.getRevision() >= a.getRevision() ? b : a));
        // 2. group by decision, rubric, namespace
        Map<String, List<QualityEvent>> groups = new LinkedHashMap<>();
        latest.values().stream()
                .filter(e -> e.getOutcome() != QualityOutcome.UNKNOWN)
                .forEach(e -> groups.computeIfAbsent(group(e), k -> new ArrayList<>()).add(e));
        List<Label> labels = new ArrayList<>();
        groups.keySet().stream().sorted().forEach(k -> labels.add(resolve(groups.get(k))));
        return labels;
    }

    private static Label resolve(List<QualityEvent> group) {
        int top = group.stream().mapToInt(e -> e.getSource().precedence()).max().orElse(0);
        List<QualityEvent> deciding = group.stream().filter(e -> e.getSource().precedence() == top).toList();
        boolean anySuccess = deciding.stream().anyMatch(e -> e.getOutcome() == QualityOutcome.SUCCESS);
        boolean anyFailure = deciding.stream().anyMatch(e -> e.getOutcome() == QualityOutcome.FAILURE);
        Verdict verdict = anySuccess && anyFailure ? Verdict.CONFLICT
                : anySuccess ? Verdict.SUCCESS : Verdict.FAILURE;
        boolean overridden = verdict != Verdict.CONFLICT && group.stream()
                .filter(e -> e.getSource().precedence() < top)
                .anyMatch(e -> (e.getOutcome() == QualityOutcome.SUCCESS) != (verdict == Verdict.SUCCESS));
        boolean severe = verdict == Verdict.FAILURE && deciding.stream().anyMatch(QualityEvent::isSevere);
        QualityEvent first = deciding.get(0);
        // The lane and inclusion probability are reported only when every deciding assessment agrees on them;
        // otherwise the selection mechanism is ambiguous and is reported as NONE (never averaged).
        boolean sameLane = deciding.stream().allMatch(e -> e.getLane() == first.getLane()
                && Objects.equals(e.getInclusionProbability(), first.getInclusionProbability()));
        return new Label(first.getDecisionId(), first.getRubricId(), first.getRubricVersion(),
                first.getSource().namespace(), first.getServedModel(), verdict, severe, group.size(), overridden,
                sameLane ? first.getLane() : QualityEvent.Lane.NONE,
                sameLane ? first.getInclusionProbability() : null);
    }

    public static Map<QualitySource.Namespace, Counts> count(List<Label> labels) {
        Map<QualitySource.Namespace, long[]> acc = new LinkedHashMap<>();
        for (Label l : labels) {
            long[] c = acc.computeIfAbsent(l.namespace(), k -> new long[5]);
            switch (l.verdict()) {
                case SUCCESS -> c[0]++;
                case FAILURE -> {
                    c[1]++;
                    if (l.severe()) c[2]++;
                }
                case CONFLICT -> c[3]++;
            }
            if (l.overridden()) c[4]++;
        }
        Map<QualitySource.Namespace, Counts> out = new LinkedHashMap<>();
        for (QualitySource.Namespace n : QualitySource.Namespace.values()) {
            long[] c = acc.get(n);
            out.put(n, c == null ? Counts.EMPTY : new Counts(c[0], c[1], c[2], c[3], c[4]));
        }
        return out;
    }

    private static String identity(QualityEvent e) {
        return e.getOrgId() + "|" + e.getSource() + "|" + e.getSourceIdentity() + "|" + e.getExternalId();
    }

    private static String group(QualityEvent e) {
        return e.getOrgId() + "|" + e.getDecisionId() + "|" + e.getRubricId() + "|" + e.getRubricVersion() + "|"
                + e.getSource().namespace();
    }
}
