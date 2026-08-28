package dev.pointsman.gateway.routing.bandit;

/**
 * The learner key, as a value instead of six copies of {@code lastIndexOf(':')}.
 *
 * <p>The key names a POSTERIOR, and a posterior is a belief about one reward definition under one
 * workload. So it carries three things: the tenant, the task type, and - since the reward
 * composition became switchable - the composition the belief was trained under.
 *
 * <pre>
 *   {tenant}:{taskType}                  under the default (additive) composition
 *   {tenant}:{taskType}|rc={tag}         under any other composition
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
 */
public record SamplingKey(String tenant, String taskType, String composition) {

    /** The tag separator. Absent from tenant ids, from the closed task vocabulary, and from ':'. */
    public static final String TAG_SEPARATOR = "|rc=";

    /** The key string for a decision made under {@code composition}. */
    public static String compose(String tenant, String taskType, RewardComposition composition) {
        String key = tenant + ":" + taskType;
        String tag = composition == null ? "" : composition.tag();
        return tag.isEmpty() ? key : key + TAG_SEPARATOR + tag;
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
        String composition = "";
        int tagAt = key.lastIndexOf(TAG_SEPARATOR);
        if (tagAt >= 0) {
            body = key.substring(0, tagAt);
            composition = key.substring(tagAt + TAG_SEPARATOR.length());
        }
        int cut = body.lastIndexOf(':');
        if (cut <= 0) {
            return new SamplingKey(null, null, composition);
        }
        return new SamplingKey(body.substring(0, cut), body.substring(cut + 1), composition);
    }

    /** The human name of this key's composition ({@code "additive"} for the default). */
    public String compositionLabel() {
        return RewardComposition.label(composition);
    }

    /** Rebuilds the key string this was parsed from - the round-trip the wire relies on. */
    @Override
    public String toString() {
        String key = tenant + ":" + taskType;
        return composition.isEmpty() ? key : key + TAG_SEPARATOR + composition;
    }
}
