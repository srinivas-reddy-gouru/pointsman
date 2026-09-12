package dev.pointsman.gateway.routing.bandit;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Wire DTO sent to {@code POST /policy/reward}. */
public record PolicyRewardRequest(
        @JsonProperty("decision_id") String decisionId,
        double reward,
        @JsonProperty("latency_ms") long latencyMs,
        @JsonProperty("cost_usd") double costUsd,
        @JsonProperty("quality_score") Double qualityScore,
        // WP3 1b — self-describing attribution: the gateway decided in-process, so the reward
        // names the (tenant, taskType, arm) it belongs to; no server-side pending map involved.
        String tenant,
        @JsonProperty("task_type") String taskType,
        String arm,
        // WP3 1c — the reward's ORIGIN: "posterior" (learned decision) vs "uniform_prior"
        // (blind/cold decision). Recorded by the learner so blind-period data stays
        // distinguishable/excludable forever, even though today it updates the same way.
        @JsonProperty("decision_provenance") String decisionProvenance,
        // How many OBSERVATIONS this event is worth to the learner. Most signals compose into
        // ONE reward at request time; a signal that arrives too late to be composed (an explicit
        // rating, a judge score) travels as its own event carrying the weight it would have had
        // in the composition - otherwise a configured weight silently does nothing on the live
        // path. 1.0 = an ordinary event.
        @JsonProperty("weight") double weight,
        // R5: raw ln(prompt tokens) so the learner can build the LinTS feature vector for this
        // reward (normalized learner-side; null → LinTS state simply doesn't update).
        @JsonProperty("log_prompt_length") Double logPromptLength,
        // The reward COMPOSITION this scalar was computed under - the third part of the learner
        // key, alongside tenant and task type. It travels as its own field rather than folded
        // into either of them because the learner keys per-tenant decay config off tenant and
        // one-hots the task type: a tag inside either half would silently break both. Empty (or
        // absent, for an older gateway) means the default additive shape, and the learner then
        // composes exactly the key it always did.
        @JsonProperty("reward_composition") String rewardComposition,
        // THE EVENT'S IDENTITY, with decision_id (ruling R6, September 2026 review): a completion
        // observation, a failure and an explicit rating legitimately share a decision id, and
        // signal_kind is what keeps the learner from reading the second as a duplicate of the
        // first. A retry re-sends this object unchanged, which the learner answers with the
        // original acknowledgement and applies nothing; a rating re-submitted later carries a
        // higher revision and REPLACES its predecessor's contribution rather than counting again.
        @JsonProperty("signal_kind") String signalKind,
        @JsonProperty("revision") long revision,
        // F03 (September 2026 review), the capture half: the context this decision was MADE
        // with - feature schema, task type, raw ln(estimated prompt tokens) - carried unchanged
        // on every event kind. Distinct from log_prompt_length, which is what the learner's
        // LinTS update reads today: a feedback or failure event carries the context but leaves
        // log_prompt_length null, so the learner's handling of those events is unchanged until
        // R7 rules whether a late signal corrects the earlier reward or trains its own predictor.
        @JsonProperty("decision_context") DecisionContextDto decisionContext
) {
    /** The wire shape of {@link dev.pointsman.gateway.routing.strategy.DecisionContext}. */
    public record DecisionContextDto(@JsonProperty("schema") String schema,
                                     @JsonProperty("task_type") String taskType,
                                     @JsonProperty("log_prompt_length") double logPromptLength) {
        public static DecisionContextDto of(dev.pointsman.gateway.routing.strategy.DecisionContext c) {
            return c == null ? null : new DecisionContextDto(c.schema(), c.taskType(), c.logPromptLength());
        }
    }

    /** Pre-F03 shape: no decision context. */
    public PolicyRewardRequest(String decisionId, double reward, long latencyMs, double costUsd,
                               Double qualityScore, String tenant, String taskType, String arm,
                               String decisionProvenance, double weight, Double logPromptLength,
                               String rewardComposition, String signalKind, long revision) {
        this(decisionId, reward, latencyMs, costUsd, qualityScore, tenant, taskType, arm,
                decisionProvenance, weight, logPromptLength, rewardComposition, signalKind, revision, null);
    }

    public static final String SIGNAL_COMPLETION = "completion";
    public static final String SIGNAL_FAILURE = "failure";
    public static final String SIGNAL_FEEDBACK = "feedback";

    /** Pre-R6 shape (no event identity beyond the decision id): a completion, revision 0. */
    public PolicyRewardRequest(String decisionId, double reward, long latencyMs, double costUsd,
                               Double qualityScore, String tenant, String taskType, String arm,
                               String decisionProvenance, double weight, Double logPromptLength,
                               String rewardComposition) {
        this(decisionId, reward, latencyMs, costUsd, qualityScore, tenant, taskType, arm,
                decisionProvenance, weight, logPromptLength, rewardComposition, SIGNAL_COMPLETION, 0L);
    }

    /** Pre-R5 shape (no LinTS context). */
    public PolicyRewardRequest(String decisionId, double reward, long latencyMs, double costUsd,
                               Double qualityScore, String tenant, String taskType, String arm,
                               String decisionProvenance) {
        this(decisionId, reward, latencyMs, costUsd, qualityScore, tenant, taskType, arm,
                decisionProvenance, 1.0, null, "");
    }

    /** Pre-composition shape (default additive) - call sites that predate the switch. */
    public PolicyRewardRequest(String decisionId, double reward, long latencyMs, double costUsd,
                               Double qualityScore, String tenant, String taskType, String arm,
                               String decisionProvenance, double weight, Double logPromptLength) {
        this(decisionId, reward, latencyMs, costUsd, qualityScore, tenant, taskType, arm,
                decisionProvenance, weight, logPromptLength, "");
    }

    /** Legacy shape (decision_id-correlated; the feedback path still uses it — see TODO(1d)). */
    public PolicyRewardRequest(String decisionId, double reward, long latencyMs,
                               double costUsd, Double qualityScore) {
        this(decisionId, reward, latencyMs, costUsd, qualityScore, null, null, null, null);
    }
}
