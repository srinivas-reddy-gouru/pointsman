package dev.pointsman.gateway.routing.bandit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Wire DTO sent to {@code POST /policy/reward}. */
public record PolicyRewardRequest(
        @JsonProperty("decision_id") String decisionId,
        double reward,
        // Measured facts, NULLABLE since ts2 (accountable-learning contract, 17 Oct 2026): a ts2 rating and a ts2 failure
        // carry neither, and a ts2 completion carries a cost only when the price was known. Nothing is invented: a rating
        // is not an instant, free service cycle (audit A2c) and an unpriced model is not a free one (audit A3).
        @JsonProperty("latency_ms") Long latencyMs,
        @JsonProperty("cost_usd") Double costUsd,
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
        @JsonProperty("decision_context") DecisionContextDto decisionContext,
        // ts2 (accountable-learning contract): the semantics the event is learned under - absent for a legacy ts1 event,
        // which the learner keeps applying with its recorded weighted meaning. Taken from the sampling key's own tag, so
        // a rating carried by a pre-ts2 envelope stays ts1 and lands on the frozen ts1 posterior it belongs to.
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("learning_semantics") String learningSemantics,
        // ts2: a completion's IMMUTABLE context - what the learner recomposes a late rating from, never the live
        // configuration. Absent on every other event.
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("reward_context") RewardContextDto rewardContext,
        // ts2: the wall-clock time the gateway MADE the decision (the history window is measured against it); for a rating,
        // the memo's or the signed envelope's own time, never the caller's.
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("decision_at_ms") Long decisionAtMs,
        // ts2: a rating revision that WITHDRAWS the decision's rating, returning it to its base composition.
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("retract") Boolean retract
) {
    /** The learning semantics this gateway writes (the sampling key's {@code |ls=} tag). */
    public static final String SEMANTICS_TS2 = SamplingKey.LEARNING_SEMANTICS;

    /** Pre-ts2 shape: a legacy (ts1) event. */
    public PolicyRewardRequest(String decisionId, double reward, Long latencyMs, Double costUsd,
                               Double qualityScore, String tenant, String taskType, String arm,
                               String decisionProvenance, double weight, Double logPromptLength,
                               String rewardComposition, String signalKind, long revision,
                               DecisionContextDto decisionContext) {
        this(decisionId, reward, latencyMs, costUsd, qualityScore, tenant, taskType, arm, decisionProvenance, weight,
                logPromptLength, rewardComposition, signalKind, revision, decisionContext, null, null, null, null);
    }

    /**
     * The immutable context of one ts2 completion (contract section 3): the composition and every input it read, frozen
     * when the outcome was known. The learner recomposes the base from it on arrival and refuses a mismatch with
     * {@link #reward} above 1e-9, so this class and the learner's {@code ts2.compose} cannot drift apart silently.
     *
     * @param composition       {@code additive} or {@code rate}
     * @param qualityPreference the task's p in force
     * @param weights           the tenant's weight for every component a context can carry, plus {@code explicit}
     * @param latencyTargetMs   the latency target in force (RATE's reference cycle)
     * @param latencyMs         the measured latency
     * @param components        the PRESENT components of the base, never {@code explicit}
     * @param costAbsentReason  why there is no cost component: {@code unknown_price}, {@code cache_write},
     *                          {@code no_alternatives}, {@code degenerate_range}, {@code no_usage}, {@code invalid_usage};
     *                          null when it is present
     * @param costUsd           the request's cost at its ADMITTED prices; null when it cannot be known
     * @param priceClass        {@code declared}, {@code free} (declared zero) or {@code unknown}
     * @param servedProvider    the provider of the arm that served (the arm id's provider half)
     * @param servedModel       the model it answered as
     */
    public record RewardContextDto(@JsonProperty("composition") String composition,
                                   @JsonProperty("quality_preference") double qualityPreference,
                                   @JsonProperty("weights") java.util.Map<String, Double> weights,
                                   @JsonProperty("latency_target_ms") long latencyTargetMs,
                                   @JsonProperty("latency_ms") long latencyMs,
                                   @JsonProperty("components") java.util.Map<String, Double> components,
                                   @JsonProperty("cost_absent_reason") String costAbsentReason,
                                   @JsonProperty("cost_usd") Double costUsd,
                                   @JsonProperty("price_class") String priceClass,
                                   @JsonProperty("served_provider") String servedProvider,
                                   @JsonProperty("served_model") String servedModel) { }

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
        this(decisionId, reward, (Long) latencyMs, (Double) costUsd, qualityScore, tenant, taskType, arm,
                decisionProvenance, weight, logPromptLength, rewardComposition, signalKind, revision,
                (DecisionContextDto) null);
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
