package dev.pointsman.gateway.routing.bandit;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The one place the active {@link RewardComposition} is read from configuration, so the flip is a
 * config change and a restart - never a rebuild - and so the two readers of it (the arithmetic in
 * {@link RewardComputer} and the key partition in {@link BanditParametersRegistry}) can never
 * disagree about which shape is live.
 *
 * <pre>
 * pointsman:
 *   bandit:
 *     composition:
 *       active: additive     # default; omit the block entirely and this is what you get
 * </pre>
 *
 * <p><b>Deliberately NOT under {@code pointsman.bandit.reward}.</b> That prefix binds
 * {@link RewardProperties}, whose per-tenant weight maps are the thing the composition
 * REINTERPRETS rather than replaces, and a scalar cannot share a record's prefix. Its own block
 * also makes the flip greppable.
 *
 * <p><b>There is no restatement of this default anywhere else.</b> Not in {@code application.yml},
 * not in a {@code @Value}, not in the docker compose environment - the compact constructor below
 * is the only place {@code ADDITIVE} is chosen for an absent setting. A default restated in yaml
 * has already silently defeated a bean-level default once in this project (the cache verifier
 * flip, pinned by a test and shipped off because the shipped config restated the old value where
 * nothing tested it), which is why this comment exists rather than a convenient duplicate.
 */
@ConfigurationProperties(prefix = "pointsman.bandit.composition")
public record RewardCompositionProperties(RewardComposition active) {

    public RewardCompositionProperties {
        active = active == null ? RewardComposition.ADDITIVE : active;
    }

    /** The default-shaped instance, for call sites that construct one directly (tests, seams). */
    public static RewardCompositionProperties defaults() {
        return new RewardCompositionProperties(RewardComposition.ADDITIVE);
    }
}
