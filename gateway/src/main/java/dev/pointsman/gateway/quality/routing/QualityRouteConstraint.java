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
 */
public record QualityRouteConstraint(String decisionId, String group, String profileId, String profileDigest,
                                     String pipelineDigest, Long policyVersion, Set<String> qualified,
                                     java.util.Map<String, String> modelVersions, List<String> baselineChain,
                                     String baselineReason, String refusal, double epsilon, UUID orgId,
                                     String rubricId, String rubricVersion)
        implements RouteConstraint {

    public static final String LABEL = "quality-guarded";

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

    /** The declared version of a served model, or {@code unversioned} for a baseline without evidence. */
    public String versionOf(String model) {
        return modelVersions.getOrDefault(model, "unversioned");
    }
}
