package dev.pointsman.gateway.routing.bandit;

/**
 * HOW the per-component reward scores are combined into the one [0,1] scalar the learner
 * binarizes. Two shapes, one default, and the choice is part of what a posterior MEANS.
 *
 * <h2>ADDITIVE - the shape this project shipped with, and the default</h2>
 * <pre>reward = SUM(weight_i * component_i) / SUM(weight_i)   over components PRESENT</pre>
 * Every component is a term in one weighted mean, so latency, relative cost, length sanity and
 * quality all VOTE on the same number. That is the defect this enum exists to make switchable:
 * three efficiency terms against one quality term means a wrong answer that arrived quickly and
 * cheaply still scores respectably. Measured, not theorised - a 3000-request run over four real
 * models ranked the two most accurate arms LAST (gpt-4o-mini 0.938, deepseek 0.931, claude
 * 0.559, grok 0.388, against bake-off accuracies of 86.9 / 88.0 / 92.9 / 94.9).
 *
 * <h2>RATE - EXPERIMENTAL. Do not enable it expecting better routing</h2>
 * The shape is sound and the property below is real, but the composition as it stands does not
 * learn faster - it learns MUCH slower, and the reason is structural rather than a tuning miss.
 *
 * <p><b>The arithmetic.</b> Dividing by {@code (1 + latency/L_ref + exchange * cost)} compresses
 * realistic rewards into roughly 0.03 to 0.34. Compression alone would be harmless if the learner
 * consumed the scalar directly - but it does not: the composed reward feeds a Bernoulli
 * binarization, and the observations a Beta posterior needs to separate two arms scale as
 * {@code 1/delta^2} in the gap between them. So squeezing a 0.20 gap down to 0.04 does not cost
 * five times the requests. It costs TWENTY-FIVE times. Measured, not derived: a 3000-request run
 * over four real models never separated any arm.
 *
 * <p><b>Normalisation does not fix it.</b> The obvious repair - rescale the compressed range back
 * to [0,1] - makes the target NON-STATIONARY, because the scale then depends on the running
 * distribution of rewards. That is precisely the hazard the composition tag exists to prevent
 * (posteriors trained under two reward definitions must not be blended), reintroduced INSIDE a
 * single key where no tag can catch it. And {@code L_ref} cannot separate the two problems: it is
 * simultaneously the compression factor and the latency/quality exchange rate, so tuning it to
 * decompress the range retunes the trade the shape exists to express. One knob, two jobs.
 *
 * <p><b>The third path, as future work.</b> The compression only hurts BECAUSE of the Bernoulli
 * step - a continuous-reward posterior (Gaussian, or a Beta fed the scalar as a fractional
 * observation) would pay far less for a compressed range, since it uses the magnitude rather than
 * a coin flip derived from it. That is a real option and it is not taken here, because Bernoulli
 * Thompson was a deliberate ruling with its own reasons (a bounded, well-understood posterior with
 * a cross-language parity gate), and reopening it is its own slice rather than a tuning change.
 *
 * <h2>RATE - quality per unit of service capacity</h2>
 * <pre>reward = quality / (1 + latency/L_ref + cost_exchange * relative_cost)</pre>
 * The generalisation of LQM-ContextRoute's latency-quality matching score
 * (arXiv:2605.14241, V_i = u_i / (1 + tau_i/L_ref)) to a cycle that consumes MONEY as well as
 * TIME, with the money term's exchange rate read from the same per-tenant cost weight the
 * additive shape uses - RouterBench's willingness-to-pay knob (tau(s) = q(s) - lambda*c(s))
 * expressed as "how many extra service cycles the priciest arm on the table costs".
 *
 * <p><b>The property, and why the additive shape cannot have it.</b> Quality is the whole
 * numerator; time and money only lengthen the cycle. So quality CANNOT be outvoted: at
 * quality 0 the reward is 0 no matter how fast or cheap the answer was. The additive shape can
 * only approach that by raising the quality weight without bound - and in that limit the
 * efficiency terms vanish from correct answers too, so it buys discrimination by surrendering
 * the cost/latency trade entirely. The rate shape gets both at once, which is the argument for
 * it: a gate in the numerator and a scale in the denominator do not cancel.
 *
 * <h2>What an unobserved component does</h2>
 * The additive rule ("absent from numerator AND denominator, never imputed as zero") carries
 * over as a PROPERTY, not as arithmetic - the arithmetic differs because the shape does:
 * <ul>
 *   <li><b>An unobserved consumption is not charged.</b> A missing latency or cost term simply
 *       leaves the cycle shorter; it never imputes a zero-cost or an infinite-cost arm. Ruling
 *       2's three cost omissions (fewer than two candidates, degenerate price range, a request
 *       that WROTE a cache entry) carry over verbatim and for their original reasons.</li>
 *   <li><b>An unobserved quality signal is not imputed.</b> The numerator is the weighted mean
 *       over the quality components present, exactly as before.</li>
 *   <li><b>No quality component at all means there is no rate to report.</b> A ratio whose
 *       numerator was never observed is not a number, and the two dishonest fillings are both
 *       available and both wrong: 0.0 punishes an arm for a missing signal (the thing the
 *       present-only rule exists to forbid), and 0.5 invents an observation. So the reward is
 *       ABSENT and nothing is delivered - counted, never silent. Reachable only when the
 *       provider returned no usage at all, since length sanity is otherwise always present.</li>
 * </ul>
 *
 * <h2>The hard-failure floor is untouched</h2>
 * A failed attempt still rewards exactly 0.0 as an OVERRIDE that returns before any composition
 * runs, so it dominates under both shapes by construction rather than by arithmetic.
 *
 * <h2>Posteriors trained under the two shapes are incomparable</h2>
 * A Beta posterior is a belief about ONE reward definition; blending two into one distribution
 * is worse than either. So the composition is folded into the sampling key
 * ({@link SamplingKey}), exactly as the embedder fingerprint is folded into the semantic cache's
 * scope - the flip repartitions rather than corrupts, old posteriors freeze intact, and both
 * sets are visible side by side on the belief surface. {@link #ADDITIVE} carries the EMPTY tag,
 * so every key under the default is byte-identical to the keys this project already has.
 */
public enum RewardComposition {

    /** The weighted mean over present components. The default; tag is empty by design. */
    ADDITIVE(""),

    /** Quality per service cycle. EXPERIMENTAL: the shape is sound but its compressed range costs
     *  ~25x the observations through the Bernoulli step. See the class javadoc. */
    RATE("rate");

    private final String tag;

    RewardComposition(String tag) {
        this.tag = tag;
    }

    /** The sampling-key tag: {@code ""} for the default (no key changes), else the shape's name. */
    public String tag() {
        return tag;
    }

    /**
     * The human name of a key's composition tag: {@code ""} is the default shape. An UNKNOWN tag
     * is returned verbatim rather than folded into {@link #ADDITIVE} - a key written by a newer
     * gateway must stay distinct on every surface, because reading it as the default is exactly
     * the silent merge of two reward definitions this enum exists to prevent.
     */
    public static String label(String tag) {
        return tag == null || tag.isEmpty() ? "additive" : tag;
    }

    /* THE QUALITY-PREFERENCE PARTITIONING RULING (2026-09-01). The preference does NOT join
     * this tag. The tag partitions posteriors when the reward's MEANING changes shape
     * (ADDITIVE vs RATE measure different quantities); the preference reweights the same
     * measurements within one shape, which is the latency-target precedent - retuning
     * POINTSMAN_BANDIT_REWARD_LATENCY_TARGET_MS re-scores without re-keying, and nobody has
     * ever wanted a fresh posterior per target value. Partitioning per preference value would
     * reset learning on every nudge of a dial whose entire purpose is to be nudged; the cost
     * accepted in exchange is that a posterior blends observations scored under the old and
     * new preference for one mixing period after a change, exactly as it does after a
     * latency-target change. */
}
