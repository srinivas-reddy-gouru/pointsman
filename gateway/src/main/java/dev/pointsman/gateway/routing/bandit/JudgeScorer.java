package dev.pointsman.gateway.routing.bandit;

import java.util.Optional;

/**
 * The R3 Layer-4 hook (docs/project/research/bandit-routing-research.md §R3): an LLM-as-judge scores response
 * quality → [0,1]. This slice defines the SEAM, not the infrastructure — no judge model is
 * built or called by default ({@code pointsman.bandit.reward.judge.enabled=false}; it costs money and
 * must be sampled, never on every request). A future implementation registers a bean; the
 * component is simply absent until then (missing ≠ zero). Judge bias is real — a judge score is
 * a PROXY with its own preferences; prefer pairwise judging when this is built.
 */
public interface JudgeScorer {

    /** A quality score in [0,1] for the served response, or empty to leave the component absent. */
    Optional<Double> score(String model, String taskType);
}
