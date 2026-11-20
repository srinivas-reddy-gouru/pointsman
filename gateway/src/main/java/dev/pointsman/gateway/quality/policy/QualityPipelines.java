package dev.pointsman.gateway.quality.policy;

import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.adjudication.EvaluationPipeline;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * The served side of {@link EvaluationPipeline}: what a policy profile's pipeline IS, given the cascade configuration
 * of its group. Promotion, serving and audit capture all ask this one place, so the three can never compute the
 * served pipeline differently from each other.
 */
public final class QualityPipelines {

    private final Function<String, String> cascadeOf;

    public QualityPipelines(Function<String, String> cascadeOfGroup) {
        this.cascadeOf = cascadeOfGroup == null ? g -> EvaluationPipeline.NO_CASCADE : cascadeOfGroup;
    }

    /** No cascade anywhere: the default before the configuration wires one. */
    public static QualityPipelines none() {
        return new QualityPipelines(null);
    }

    /** The configured cascade of each group: its verifier spec where the cascade is on for it, else "none". */
    public static QualityPipelines from(QualityProperties props) {
        return new QualityPipelines(g -> props.cascade().enabled() && props.cascade().groups().contains(g)
                ? props.cascade().verifier().trim() : EvaluationPipeline.NO_CASCADE);
    }

    public String cascadeOf(String group) {
        String c = cascadeOf.apply(group);
        return c == null || c.isBlank() ? EvaluationPipeline.NO_CASCADE : c;
    }

    public String of(QualityPolicySnapshot.RuntimeProfile p) {
        return EvaluationPipeline.digest(p.taskSource(), p.classifier(), List.copyOf(p.hintTaskTypes()), p.baselineChain(),
                cascadeOf(p.group()));
    }

    public String of(QualityPolicyDocument.Profile p) {
        List<String> chain = new ArrayList<>();
        chain.add(p.baseline());
        if (p.baselineFallbacks() != null) chain.addAll(p.baselineFallbacks());
        String source = p.pipeline() == null || p.pipeline().taskSource() == null ? "group_default" : p.pipeline().taskSource();
        String classifier = p.pipeline() == null ? null : p.pipeline().classifier();
        List<String> types = p.hints() == null || p.hints().taskTypes() == null ? List.of() : p.hints().taskTypes();
        return EvaluationPipeline.digest(source, classifier, types, chain, cascadeOf(p.group()));
    }
}
