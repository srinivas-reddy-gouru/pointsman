package dev.pointsman.gateway.quality.adjudication;

import dev.pointsman.gateway.quality.EvidenceKeys;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * THE one definition of "the pipeline evidence was gathered through", computed the same way from an evaluation spec
 * (what was evaluated), from a policy profile (what will be served) and at serve time (what WAS served, captured on
 * every audit selection). Evidence applies only where the two digests are equal.
 *
 * <p>Bound, because the gateway controls them: how the task reaches its profile (task source, classifier version and
 * the task-type mapping that routes labels to profiles), the baseline chain the candidate was compared against, and
 * whether a cascade verifier sits between the answer and the client. NOT bound, because the gateway never sees them
 * as configuration: the client's prompt template and generation parameters. Evidence is therefore a model + gateway
 * pipeline claim; a client that changes its prompts changes the task distribution, which no digest here can detect.
 * That limit is stated in the operator docs rather than hidden behind a stronger-sounding name.
 */
public final class EvaluationPipeline {

    /** The cascade token for "no cascade between this answer and the client". */
    public static final String NO_CASCADE = "none";

    private EvaluationPipeline() {
    }

    /**
     * @param taskSource    group_default, hint or jev
     * @param classifier    the classifier version when the task source is jev, else null
     * @param taskTypes     the task labels that select this profile (order-free)
     * @param baselineChain the baseline then its declared fallbacks, IN ORDER (order is the comparison made)
     * @param cascade       {@link #NO_CASCADE} or the verifier spec a cascade group applies
     */
    public static String digest(String taskSource, String classifier, List<String> taskTypes, List<String> baselineChain,
                                String cascade) {
        List<String> parts = new ArrayList<>();
        parts.add("eval-pipeline/v1");
        parts.add(String.valueOf(taskSource));
        parts.add(String.valueOf(classifier));
        parts.add(String.join(",", new TreeSet<>(taskTypes == null ? List.of() : taskTypes)));
        parts.add(String.join(">", baselineChain == null ? List.of() : baselineChain));
        parts.add(cascade == null || cascade.isBlank() ? NO_CASCADE : cascade.trim());
        return EvidenceKeys.sha256(parts.toArray(String[]::new));
    }

    /** What an evaluation spec says it evaluated. */
    public static String of(EvaluationSpec spec) {
        EvaluationSpec.Pipeline p = spec.pipeline();
        List<String> chain = new ArrayList<>();
        chain.add(spec.baseline().model());
        if (p.baselineFallbacks() != null) chain.addAll(p.baselineFallbacks());
        return digest(p.taskSource(), p.classifier(), p.taskTypes(), chain, p.cascade());
    }
}
