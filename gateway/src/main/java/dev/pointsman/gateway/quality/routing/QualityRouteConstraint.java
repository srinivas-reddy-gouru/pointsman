package dev.pointsman.gateway.quality.routing;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RouteConstraint;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One request's quality boundary: the models currently QUALIFIED for its profile (unexpired evidence, registry row
 * unchanged) plus the declared BASELINE chain. Nothing else may serve the request - not affinity, not family
 * preference, not any ladder rung. When the policy cannot be applied at all ({@link #refusal} non-null) the boundary
 * is empty and the request is refused.
 *
 * <p>Immutable. {@link #permits} is a set lookup - no I/O on the request path.
 *
 * @param decisionId     the quality decision's id, the one the receipt carries
 * @param group          the routing group
 * @param profileId      the profile in force, or null when the policy could not be applied
 * @param profileDigest  digest of that profile's content
 * @param pipelineDigest digest of how this request reached the profile (task source, cache and fallback policy)
 * @param policyVersion  the policy version in force, or null when none is loaded
 * @param qualified      model ids qualified for this request right now
 * @param modelVersions  declared model version per qualified model id
 * @param baselineChain  the declared baseline and its declared fallbacks, in order
 * @param baselineReason why the baseline would serve when it does (closed vocabulary)
 * @param refusal        non-null = the boundary is empty for this closed reason
 * @param epsilon        the profile's bounded exploration share inside the qualified set
 * @param orgId          the organization this request was served for, when it has one
 * @param rubricId       the profile's rubric (what an audit of this response is judged against)
 * @param rubricVersion  the rubric's version
 * @param profileReason  how the profile was chosen: {@code default}, {@code hint}, {@code jev:<task>} or the closed
 *                       reason the default applied instead ({@code jev_unavailable}, {@code jev_<jev reason>},
 *                       {@code classifier_version_mismatch}, {@code jev_no_profile})
 * @param selection      how a model is chosen inside the qualified set: {@code cheapest} (declared price, the default)
 *                       or {@code bandit} (the reward-learning sampler, only ever over qualified candidates)
 * @param feedbackFloor  the profile's {@code feedback_floor} the exclusions were judged against, or null
 * @param feedbackExcluded qualified models this organisation's quality LABELS put below the floor (review 17 Oct 2026,
 *                       F1). They are already REMOVED from {@link #qualified}, so they are outside this boundary for
 *                       every path - the strategy, exploration, affinity, family preference and every ladder hop. The
 *                       declared baseline chain is never excluded; when every qualified model is excluded,
 *                       {@link #baselineReason} is {@code feedback_floor}.
 */
public record QualityRouteConstraint(String decisionId, String group, String profileId, String profileDigest,
                                     String pipelineDigest, Long policyVersion, Set<String> qualified,
                                     java.util.Map<String, String> modelVersions, List<String> baselineChain,
                                     String baselineReason, String refusal, double epsilon, UUID orgId,
                                     String rubricId, String rubricVersion, String profileReason,
                                     String selection, Double feedbackFloor, Set<String> feedbackExcluded)
        implements RouteConstraint {

    public QualityRouteConstraint {
        feedbackExcluded = feedbackExcluded == null ? Set.of() : Set.copyOf(feedbackExcluded);
    }

    /** Without feedback exclusions (every profile without a {@code feedback_floor}). */
    public QualityRouteConstraint(String decisionId, String group, String profileId, String profileDigest,
                                  String pipelineDigest, Long policyVersion, Set<String> qualified,
                                  java.util.Map<String, String> modelVersions, List<String> baselineChain,
                                  String baselineReason, String refusal, double epsilon, UUID orgId,
                                  String rubricId, String rubricVersion, String profileReason, String selection) {
        this(decisionId, group, profileId, profileDigest, pipelineDigest, policyVersion, qualified, modelVersions,
                baselineChain, baselineReason, refusal, epsilon, orgId, rubricId, rubricVersion, profileReason,
                selection, null, Set.of());
    }

    public static final String LABEL = "quality-guarded";

    /** Pre-selection shape: cost-first inside the qualified set. */
    public QualityRouteConstraint(String decisionId, String group, String profileId, String profileDigest,
                                  String pipelineDigest, Long policyVersion, Set<String> qualified,
                                  java.util.Map<String, String> modelVersions, List<String> baselineChain,
                                  String baselineReason, String refusal, double epsilon, UUID orgId,
                                  String rubricId, String rubricVersion, String profileReason) {
        this(decisionId, group, profileId, profileDigest, pipelineDigest, policyVersion, qualified, modelVersions,
                baselineChain, baselineReason, refusal, epsilon, orgId, rubricId, rubricVersion, profileReason,
                "cheapest");
    }

    /** True when the profile hands the qualified candidates to the bandit instead of ranking them by price. */
    public boolean banditSelection() {
        return "bandit".equals(selection);
    }

    /** True when the profile hands the qualified candidates to the cost sampler ({@link QualityCostSelector}). */
    public boolean costSelection() {
        return "cost".equals(selection);
    }

    @Override
    public boolean permits(RouteCandidate candidate) {
        return refusal == null && candidate != null
                && (qualified.contains(candidate.model()) || baselineChain.contains(candidate.model()));
    }

    @Override
    public String label() {
        return LABEL;
    }

    /** How a served model stands against this boundary: {@code qualified}, {@code baseline} or {@code outside}. */
    public String classify(String servedModel) {
        if (refusal == null && qualified.contains(servedModel)) {
            return "qualified";
        }
        if (refusal == null && baselineChain.contains(servedModel)) {
            return "baseline";
        }
        return "outside";
    }

    /**
     * Deterministic cost-first (epsilon 0) is 1.0. With exploration the whole policy picks an action with probability
     * (1 - epsilon) * [action is the cost-first pick] + epsilon * P_thompson(action), and P_thompson has no closed form,
     * so the marginal is UNKNOWN: null, never the branch probability. Bandit selection is a posterior draw, so it is
     * never deterministic either (the bandit's own decision log carries its sampling record).
     */
    @Override
    public Double loggedPropensity(dev.pointsman.gateway.routing.strategy.RoutingDecision decision) {
        return epsilon == 0.0 && refusal == null && !banditSelection() && !costSelection() ? 1.0 : null;
    }

    @Override
    public java.util.Map<String, Object> decisionRecord(dev.pointsman.gateway.routing.strategy.RoutingDecision decision) {
        String provenance = decision.provenance() == null ? "" : decision.provenance();
        String branch = provenance.equals("quality:explore") ? "explore"
                : provenance.startsWith("quality:baseline") ? "baseline"
                : provenance.startsWith("quality:bandit") ? "bandit"
                : provenance.equals("quality:cost") ? "cost"
                : provenance.equals("quality:qualified") ? "cost_first" : "shortcut";
        java.util.Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("v", "quality-v1");
        r.put("branch", branch);
        r.put("epsilon", epsilon);
        // The probability of the BRANCH, not of the action. Recorded so an evaluator can reconstruct; it is never
        // the logged propensity.
        // Explicit Double operands: a mixed conditional would unbox the null (baseline branch) into a double and throw.
        Double branchProbability = branch.equals("explore") ? Double.valueOf(epsilon)
                : branch.equals("cost_first") ? Double.valueOf(1.0 - epsilon) : null;
        r.put("branch_probability", branchProbability);
        r.put("propensity_kind", epsilon == 0.0 && !banditSelection() && !costSelection() ? "deterministic"
                : "unknown_marginal");
        r.put("selection", selection);
        r.put("qualified", qualified.stream().sorted().toList());
        r.put("baseline_chain", baselineChain);
        r.put("policy_version", policyVersion);
        r.put("profile", profileId);
        r.put("profile_reason", profileReason);
        if (feedbackFloor != null) {
            r.put("feedback_floor", feedbackFloor);
            r.put("feedback_excluded", feedbackExcluded.stream().sorted().toList());
        }
        return r;
    }

    /** The declared version of a served model, or {@code unversioned} for a baseline without evidence. */
    public String versionOf(String model) {
        return modelVersions.getOrDefault(model, "unversioned");
    }
}
