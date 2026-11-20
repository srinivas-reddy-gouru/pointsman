package dev.pointsman.gateway.routing.bandit;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The partition ruling, pinned: a posterior is a belief about ONE reward definition, so the
 * composition is part of the key that names it - the same move the semantic cache makes with the
 * embedder fingerprint, for the same reason (when the meaning of stored evidence changes,
 * partition it rather than blend it).
 *
 * <p>The two halves of the key must survive the tag untouched, and three separate consumers are
 * why: per-tenant reward weights key off the tenant, the learner's decay/cap/change-point
 * overrides key off the same string, and the LinTS feature vector one-hots the task type. A tag
 * inside either half would break all three silently.
 */
class SamplingKeyPartitionTest {

    private static final String TENANT = UUID.randomUUID().toString();

    /**
     * M-KEY-SEMANTICS-PARTITIONS (replaces M-KEY-DEFAULT-UNCHANGED, accountable-learning contract, 17 Oct 2026). The
     * old pin - the default shape writes byte-for-byte the key this project always wrote - held while evidence kept one
     * meaning. ts2 changes what a unit of evidence MEANS (one bounded unit per observation, ratings revise and never add),
     * so the key now carries the semantics as a SUFFIX: every key this gateway composes is the legacy key plus
     * {@code |ls=ts2}. The same partition-not-migrate move as the composition tag, for the same reason: the ts1 posteriors
     * freeze intact under their untagged keys, readable and attributable to their own rule, and are never pooled with ts2.
     */
    @Test
    void M_KEY_SEMANTICS_PARTITIONS_everyComposedKeyIsTheLegacyKeyPlusTheSemanticsTag() {
        assertThat(SamplingKey.compose(TENANT, "chat", RewardComposition.ADDITIVE))
                .isEqualTo(TENANT + ":chat|ls=ts2");
        assertThat(SamplingKey.compose(TENANT, "chat", null))
                .isEqualTo(TENANT + ":chat|ls=ts2");
        assertThat(SamplingKey.compose(TENANT, "chat", RewardComposition.RATE))
                .isEqualTo(TENANT + ":chat|rc=rate|ls=ts2");
        assertThat(RewardComposition.ADDITIVE.tag()).isEmpty();

        // a legacy key is still read, as ts1, and round-trips untouched - never silently upgraded
        for (String legacy : new String[] {TENANT + ":chat", TENANT + ":chat|rc=rate"}) {
            SamplingKey parsed = SamplingKey.parse(legacy);
            assertThat(parsed.ts2()).isFalse();
            assertThat(parsed).hasToString(legacy);
        }
        assertThat(SamplingKey.parse(SamplingKey.compose(TENANT, "chat", null)).ts2()).isTrue();
        assertThat(SamplingKey.parse(TENANT + ":chat|ls=ts9").ts2()).as("an unknown semantics is not ts2").isFalse();
    }

    /**
     * M-KEY-PARTITIONS. A different composition writes a different key, so two beliefs about the
     * same tenant and task never land in one Beta distribution. Flipping back resumes the original
     * key, which is what makes the flag reversible rather than destructive.
     */
    @Test
    void M_KEY_PARTITIONS_adifferentCompositionIsADifferentPosterior() {
        String additive = SamplingKey.compose(TENANT, "chat", RewardComposition.ADDITIVE);
        String rate = SamplingKey.compose(TENANT, "chat", RewardComposition.RATE);

        assertThat(rate).isNotEqualTo(additive);
        assertThat(rate).startsWith(TENANT + ":chat");       // the prefix predicate below still works
        assertThat(additive).startsWith(TENANT + ":chat");
        assertThat(SamplingKey.compose(TENANT, "chat", RewardComposition.ADDITIVE))
                .isEqualTo(additive);            // flipping back resumes, never merges
    }

    /**
     * M-KEY-HALVES-CLEAN. The load-bearing one. Parsing a TAGGED key yields a tenant and a task
     * type with no residue, so the three consumers named in the class comment keep resolving
     * exactly as they did.
     */
    @Test
    void M_KEY_HALVES_CLEAN_theTagNeverLeaksIntoTenantOrTaskType() {
        SamplingKey parsed = SamplingKey.parse(
                SamplingKey.compose(TENANT, "reasoning", RewardComposition.RATE));

        assertThat(parsed.tenant()).isEqualTo(TENANT);
        assertThat(parsed.taskType()).isEqualTo("reasoning");
        assertThat(parsed.composition()).isEqualTo("rate");
        assertThat(parsed.compositionLabel()).isEqualTo("rate");

        // A per-tenant reward override still resolves off the parsed tenant - the concrete
        // consequence of the property above, not a restatement of it.
        RewardProperties props = new RewardProperties(2000L, 1.0, null, null,
                java.util.Map.of(TENANT, new RewardProperties.TenantOverride(7.0, null)));
        assertThat(props.costWeightFor(parsed.tenant())).isEqualTo(7.0);
    }

    /**
     * M-KEY-ROUND-TRIP. Parse and rebuild is the identity, on both shapes. The reward wire relies
     * on it: the gateway splits the key into (tenant, task_type, reward_composition) and the
     * learner reassembles the same string, so a divergence here is a silent permanent cold start.
     */
    @Test
    void M_KEY_ROUND_TRIP_splitAndReassembleIsTheIdentity() {
        for (RewardComposition c : RewardComposition.values()) {
            String key = SamplingKey.compose(TENANT, "summarize", c);
            assertThat(SamplingKey.parse(key)).hasToString(key);
            // the learner reassembles (tenant, task_type, reward_composition) and appends ITS tag: the same string
            SamplingKey parsed = SamplingKey.parse(key);
            String reassembled = parsed.tenant() + ":" + parsed.taskType()
                    + (parsed.composition().isEmpty() ? "" : SamplingKey.TAG_SEPARATOR + parsed.composition())
                    + SamplingKey.SEMANTICS_SEPARATOR + SamplingKey.LEARNING_SEMANTICS;
            assertThat(reassembled).isEqualTo(key);
        }
    }

    /**
     * M-KEY-UNKNOWN-TAG-STAYS-DISTINCT. A key written by a NEWER gateway - a composition this
     * build has never heard of - is reported verbatim rather than folded into the default. Reading
     * it as "additive" would be exactly the silent merge of two reward definitions the partition
     * exists to prevent.
     */
    @Test
    void M_KEY_UNKNOWN_TAG_STAYS_DISTINCT_aNewerShapeIsNeverReadAsTheDefault() {
        SamplingKey parsed = SamplingKey.parse(TENANT + ":chat|rc=some-future-shape");

        assertThat(parsed.tenant()).isEqualTo(TENANT);
        assertThat(parsed.taskType()).isEqualTo("chat");
        assertThat(parsed.compositionLabel()).isEqualTo("some-future-shape");
        assertThat(parsed.compositionLabel()).isNotEqualTo("additive");
    }

    /**
     * M-KEY-UNPARSEABLE-IS-NULL-NOT-A-GUESS. A null or shapeless key yields null halves - the same
     * "cannot tell" the six hand-rolled splits this seam replaced already produced. It must not
     * start inventing a tenant.
     */
    @Test
    void M_KEY_UNPARSEABLE_IS_NULL_NOT_A_GUESS() {
        assertThat(SamplingKey.parse(null).tenant()).isNull();
        assertThat(SamplingKey.parse(null).taskType()).isNull();
        assertThat(SamplingKey.parse("no-colon-here").tenant()).isNull();
        assertThat(SamplingKey.parse(":leading").tenant()).isNull();
    }

    /**
     * M-KEY-TENANT-PREFIX-ISOLATION. The belief surface keeps tenants apart with a prefix match on
     * {@code org + ":"}. The tag is a SUFFIX, so it cannot move a workload out of its org's prefix
     * (which would hide it) or into another's (which would leak it). Both directions pinned.
     */
    @Test
    void M_KEY_TENANT_PREFIX_ISOLATION_survivesTheTag() {
        String orgA = UUID.randomUUID().toString();
        String orgB = UUID.randomUUID().toString();

        for (RewardComposition c : RewardComposition.values()) {
            assertThat(SamplingKey.compose(orgA, "chat", c)).startsWith(orgA + ":");
            assertThat(SamplingKey.compose(orgB, "chat", c)).doesNotStartWith(orgA + ":");
        }
        // "a" must not match "ab" - the delimiter is part of the prefix, tag or no tag.
        assertThat(SamplingKey.compose("ab", "chat", RewardComposition.RATE))
                .doesNotStartWith("a:");
    }
}
