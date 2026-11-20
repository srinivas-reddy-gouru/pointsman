package dev.pointsman.gateway.quality.policy;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;

/**
 * The versioned quality policy (schema {@value #SCHEMA}). An operator drafts it; the server fills every evidence
 * binding ({@code registry_digest}, {@code spec_sha256}, {@code evidence_expires_at}) at promotion from the epoch
 * it names and the live registry, so a draft cannot assert evidence it does not have.
 */
public record QualityPolicyDocument(
        @JsonProperty("schema") String schema,
        @JsonProperty("expires_at") Instant expiresAt,
        @JsonProperty("profiles") List<Profile> profiles) {

    public static final String SCHEMA = "pointsman.quality-policy/v1";
    /** The hard ceiling on bounded quality-only exploration inside the qualified set. */
    public static final double MAX_EPSILON = 0.2;

    /**
     * One task profile for one group.
     *
     * @param id                 profile id (also the evaluation specs' {@code profile_id})
     * @param group              the routing group this profile governs
     * @param defaultForGroup    the profile used when no authorized hint selects another (exactly one per group)
     * @param rubric             what success means for this task
     * @param baseline           the operator-approved operational baseline model (not presumed correct)
     * @param baselineFallbacks  declared eligible fallbacks for the baseline, tried in order
     * @param orgs               organizations this profile applies to; empty = every organization
     * @param hints              which caller task-type hints may select this profile, and how far they are trusted
     * @param pipeline           how the task was resolved when the evidence was gathered; must match the specs
     * @param exploration        optional bounded quality-only exploration inside the qualified set
     * @param qualified          the qualified models; each names the epoch whose adjudication qualified it
     * @param selection          how to choose AMONG the qualified models: {@code cheapest} (absent = the default: the
     *                           lowest declared blended price) or {@code bandit} (the in-process Thompson bandit over
     *                           the qualified, filtered candidates; it adapts to latency, failures and price drift,
     *                           and never decides what is qualified). Omitted from the canonical form when absent, so
     *                           an existing document's profile digest is unchanged.
     */
    public record Profile(
            @JsonProperty("id") String id,
            @JsonProperty("group") String group,
            @JsonProperty("default_for_group") Boolean defaultForGroup,
            @JsonProperty("rubric") Rubric rubric,
            @JsonProperty("baseline") String baseline,
            @JsonProperty("baseline_fallbacks") List<String> baselineFallbacks,
            @JsonProperty("orgs") List<String> orgs,
            @JsonProperty("hints") Hints hints,
            @JsonProperty("pipeline") Pipeline pipeline,
            @JsonProperty("exploration") Exploration exploration,
            @JsonProperty("qualified") List<Qualified> qualified,
            @JsonProperty("selection") @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String selection,
            @JsonProperty("feedback_floor") @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Double feedbackFloor) {

        /** Without a feedback floor (every document before 16 Oct 2026 and every non-cost profile). */
        public Profile(String id, String group, Boolean defaultForGroup, Rubric rubric, String baseline,
                       List<String> baselineFallbacks, List<String> orgs, Hints hints, Pipeline pipeline,
                       Exploration exploration, List<Qualified> qualified, String selection) {
            this(id, group, defaultForGroup, rubric, baseline, baselineFallbacks, orgs, hints, pipeline, exploration,
                    qualified, selection, null);
        }

        public static final String SELECTION_CHEAPEST = "cheapest";
        public static final String SELECTION_BANDIT = "bandit";
        /** Thompson sampling on observed cost per completed call ({@code QualityCostSelector}). */
        public static final String SELECTION_COST = "cost";

        /** The pre-selection shape: every existing document and call site means {@code cheapest}. */
        public Profile(String id, String group, Boolean defaultForGroup, Rubric rubric, String baseline,
                       List<String> baselineFallbacks, List<String> orgs, Hints hints, Pipeline pipeline,
                       Exploration exploration, List<Qualified> qualified) {
            this(id, group, defaultForGroup, rubric, baseline, baselineFallbacks, orgs, hints, pipeline, exploration,
                    qualified, null);
        }
    }

    public record Rubric(@JsonProperty("id") String id, @JsonProperty("version") String version) {
    }

    /**
     * @param trust     {@code none} (hints never select a profile; the default applies) or {@code caller}
     * @param taskTypes the hint values that select THIS profile when trust is {@code caller}
     */
    public record Hints(@JsonProperty("trust") String trust, @JsonProperty("task_types") List<String> taskTypes) {
    }

    /**
     * @param taskSource {@code group_default}, {@code hint} or {@code jev}
     * @param classifier the classifier model version when the task source is {@code jev}, else null
     */
    public record Pipeline(@JsonProperty("task_source") String taskSource,
                           @JsonProperty("classifier") String classifier) {
    }

    public record Exploration(@JsonProperty("epsilon") Double epsilon) {
    }

    public record Qualified(@JsonProperty("model") String model,
                            @JsonProperty("model_version") String modelVersion,
                            @JsonProperty("epoch_id") String epochId,
                            @JsonProperty("spec_sha256") String specSha256,
                            @JsonProperty("registry_digest") String registryDigest,
                            @JsonProperty("evidence_expires_at") Instant evidenceExpiresAt,
                            /** Server-bound (review 07, R4): the evaluation-pipeline digest the evidence was gathered
                             *  through, equal to the profile's at promotion. Null = a pre-repair entry: never served
                             *  as qualified. */
                            @JsonProperty("pipeline_digest") String pipelineDigest,
                            /** Server-bound (review 10, C1): the registry digest the evaluated BASELINE had at
                             *  registration. The relative evidence is about that baseline; a repointed baseline row
                             *  makes the entry stale while serving. Null = a pre-repair entry: never served as
                             *  qualified. */
                            @JsonProperty("baseline_digest") String baselineDigest) {

        public Qualified(String model, String modelVersion, String epochId, String specSha256, String registryDigest,
                         Instant evidenceExpiresAt) {
            this(model, modelVersion, epochId, specSha256, registryDigest, evidenceExpiresAt, null, null);
        }

        public Qualified(String model, String modelVersion, String epochId, String specSha256, String registryDigest,
                         Instant evidenceExpiresAt, String pipelineDigest) {
            this(model, modelVersion, epochId, specSha256, registryDigest, evidenceExpiresAt, pipelineDigest, null);
        }
    }
}
