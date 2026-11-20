package dev.pointsman.gateway.routing.bandit;

/**
 * The learner key, as a value instead of six copies of {@code lastIndexOf(':')}.
 *
 * <p>The key names a POSTERIOR, and a posterior is a belief about one reward definition under one
 * workload. So it carries three things: the tenant, the task type, and - since the reward
 * composition became switchable - the composition the belief was trained under.
 *
 * <pre>
 *   {tenant}:{taskType}|ls=ts2           under the default (additive) composition
 *   {tenant}:{taskType}|rc={tag}|ls=ts2  under any other composition
 *   {tenant}:{taskType}[|rc={tag}]       a legacy (ts1) key, read but never written since 17 Oct 2026
 * </pre>
 *
 * <h2>Why the default's tag is empty</h2>
 * Every key this project has ever written, persisted, or published is byte-identical under
 * {@link RewardComposition#ADDITIVE}. Flipping the flag does not migrate, rewrite or invalidate
 * anything: it starts writing a DIFFERENT key, the old posteriors freeze exactly as they stand,
 * and flipping back resumes them. The embedder-fingerprint precedent in the semantic cache
 * ({@code SemanticCache.embedderFingerprint}, folded into the L2 contract scope) is the same
 * move for the same reason - when the meaning of stored evidence changes, partition it rather
 * than blend it, and let the unreachable-but-intact old partition be the migration.
 *
 * <h2>Why the tag is a SUFFIX and not a segment</h2>
 * Three consumers read the halves and would each be poisoned by a tag inside them:
 * {@code RewardProperties.weightFor}/{@code costWeightFor} key per-tenant reward overrides off
 * the tenant; the learner's {@code BANDIT_TENANT_CONFIG} keys gamma/cap/change-point off the
 * same string; and {@code build_feature_vector} one-hots the task type, so a tagged task type
 * would silently produce an all-zero task encoding for LinTS. A trailing {@code |rc=} leaves
 * both halves exactly as they were, and leaves the belief surface's tenant-isolation predicate
 * (a prefix match on {@code org + ":"}) untouched.
 *
 * @param tenant      the tenant id the decision was made for
 * @param taskType    the closed-vocabulary task type
 * @param composition the composition TAG, {@code ""} for the default - kept as the raw string,
 *                    never coerced to a known enum value, so a key written by a newer gateway
 *                    stays distinguishable instead of masquerading as the default
 * @param semantics   the LEARNING SEMANTICS the posterior was trained under (accountable-learning contract, 17 Oct
 *                    2026): {@code "ts2"} for every key this gateway composes - one bounded unit of evidence per
 *                    observation, ratings revise and never add; {@code ""} for a legacy (ts1) key, whose weighted
 *                    evidence keeps its recorded meaning and is never read as ts2. The same partition-not-migrate move
 *                    as the composition tag: the ts1 posteriors freeze intact under their untagged keys.
 */
public record SamplingKey(String tenant, String taskType, String composition, String semantics) {

    /** The tag separator. Absent from tenant ids, from the closed task vocabulary, and from ':'. */
    public static final String TAG_SEPARATOR = "|rc=";
    /** The learning-semantics separator; the learner's {@code ts2.TAG} is this plus {@link #LEARNING_SEMANTICS}. */
    public static final String SEMANTICS_SEPARATOR = "|ls=";
    /** The semantics every decision of this gateway is learned under. */
    public static final String LEARNING_SEMANTICS = "ts2";

    /** A legacy (ts1) key: no semantics tag. */
    public SamplingKey(String tenant, String taskType, String composition) {
        this(tenant, taskType, composition, "");
    }

    /** The key string for a decision made under {@code composition}, learned under ts2. */
    public static String compose(String tenant, String taskType, RewardComposition composition) {
        String key = tenant + ":" + taskType;
        String tag = composition == null ? "" : composition.tag();
        return (tag.isEmpty() ? key : key + TAG_SEPARATOR + tag) + SEMANTICS_SEPARATOR + LEARNING_SEMANTICS;
    }

    /** Whether this key's posterior is learned under ts2 (and its rewards must be posted as ts2). */
    public boolean ts2() {
        return LEARNING_SEMANTICS.equals(semantics);
    }

    /**
     * Splits a key back into its parts. A null key, or one without the ':' the construction
     * always writes, yields null halves - the same "cannot tell" the call sites this replaces
     * already produced, rather than a guess.
     */
    public static SamplingKey parse(String key) {
        if (key == null) {
            return new SamplingKey(null, null, "");
        }
        String body = key;
        String semantics = "";
        int semanticsAt = body.lastIndexOf(SEMANTICS_SEPARATOR);
        if (semanticsAt >= 0) {
            semantics = body.substring(semanticsAt + SEMANTICS_SEPARATOR.length());
            body = body.substring(0, semanticsAt);
        }
        String composition = "";
        int tagAt = body.lastIndexOf(TAG_SEPARATOR);
        if (tagAt >= 0) {
            composition = body.substring(tagAt + TAG_SEPARATOR.length());
            body = body.substring(0, tagAt);
        }
        int cut = body.lastIndexOf(':');
        if (cut <= 0) {
            return new SamplingKey(null, null, composition, semantics);
        }
        return new SamplingKey(body.substring(0, cut), body.substring(cut + 1), composition, semantics);
    }

    /** The human name of this key's composition ({@code "additive"} for the default). */
    public String compositionLabel() {
        return RewardComposition.label(composition);
    }

    /** Rebuilds the key string this was parsed from - the round-trip the wire relies on. */
    @Override
    public String toString() {
        String key = tenant + ":" + taskType;
        key = composition.isEmpty() ? key : key + TAG_SEPARATOR + composition;
        return semantics == null || semantics.isEmpty() ? key : key + SEMANTICS_SEPARATOR + semantics;
    }
}
