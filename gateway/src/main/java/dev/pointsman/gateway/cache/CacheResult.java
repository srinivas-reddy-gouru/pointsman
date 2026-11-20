package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionResponse;

/**
 * Outcome of a cache lookup. {@code source} matches the {@code X-Cache} response header value;
 * {@code semantic} matches {@code X-Cache-Semantic} - the always-on disclosure of what the
 * semantic tier did for this request, so a caller staring at a suspicious answer (or a missing
 * hit) can see whether L2 was consulted, skipped, or off without a purpose-built probe. The
 * subsystem's failure mode is a confident wrong answer; it owes callers self-description.
 *
 * @param hit        whether a usable cached response was found
 * @param source     {@code "HIT-L1" | "HIT-L2" | "MISS"}
 * @param modality   the matched modality on an L2 hit; {@code null} on L1 hit / miss
 * @param similarity {@code 1.0} for L1, the cosine score for L2, {@code NaN} on miss
 * @param semantic   what the semantic tier did (consulted, skipped and why, off)
 * @param threshold  the semantic cosine threshold in force for this request's modality
 *                   ({@code NaN} when no semantic tier is configured) - always on the wire, so
 *                   a suspicious hit or a missing one can be judged against the bar it faced
 * @param exactRequestKey internal exact-cache fingerprint from the selected entry; absent on legacy
 *                   entries. Promotion still requires equality and current replay authorization.
 * @param response   the cached response on a hit; {@code null} on miss
 */
public record CacheResult(
        boolean hit,
        String source,
        Modality modality,
        double similarity,
        SemanticOutcome semantic,
        double threshold,
        ChatCompletionResponse response,
        @com.fasterxml.jackson.annotation.JsonIgnore String exactRequestKey) {

    /** Source-compatible constructor for callers without exact-request provenance. */
    public CacheResult(boolean hit, String source, Modality modality, double similarity,
                       SemanticOutcome semantic, double threshold, ChatCompletionResponse response) {
        this(hit, source, modality, similarity, semantic, threshold, response, null);
    }

    /** Internal fingerprint of the request that originally produced this entry, never an authorization token. */
    public CacheResult withExactRequestKey(String key) {
        return new CacheResult(hit, source, modality, similarity, semantic, threshold, response, key);
    }

    /** The same result carrying the threshold in force (applied once by CacheService). */
    public CacheResult withThreshold(double thresholdInForce) {
        return new CacheResult(hit, source, modality, similarity, semantic, thresholdInForce, response, exactRequestKey);
    }

    /**
     * What the semantic (L2) tier did for one request. {@code SKIPPED_WINDOW} is the guard from
     * the 128-token wrong-answer bug: input beyond the embedder's real window is never matched
     * on a fragment - the tier is skipped entirely and says so, so a deployment seeing hit rates
     * fall on long traffic has the reason in the header and the counter, not a mystery.
     */
    public enum SemanticOutcome {
        /** L2 was consulted: the input was embedded and the index queried. */
        CONSULTED("consulted"),
        /** The L2 breaker refused the operation; no embedding/index lookup was attempted. */
        SKIPPED_CIRCUIT_OPEN("skipped-circuit-open"),
        /** Input exceeds the embedder's window - matching would use a fragment. */
        SKIPPED_WINDOW("skipped-window"),
        /** Tool requests never touch the semantic tier (T-2). */
        SKIPPED_TOOLS("skipped-tools"),
        /** The temperature mode refused semantic serving for this temperature. */
        SKIPPED_TEMPERATURE("skipped-temperature"),
        /** The request carries an image by remote URL, whose bytes can change under the cache
         *  (September 2026 review, G02): not looked up, not stored. */
        SKIPPED_MUTABLE_IMAGE("skipped-mutable-image"),
        SKIPPED_LOGPROBS("skipped-logprobs"),
        /** An entry existed but its served model is outside THIS caller's allow set (G01): served
         *  as a miss and routed normally. The exact and semantic tiers both report it this way. */
        REPLAY_REFUSED("replay-refused"),
        /** Below the min-prompt-chars guard. */
        SKIPPED_SHORT("skipped-short"),
        /** No ready embedder for the request's modality (warming, absent, or modality off). */
        UNREADY("unready"),
        /** The cache subsystem is disabled. */
        DISABLED("disabled"),
        /** The caller opted out via X-Cache-Control. */
        BYPASSED("bypassed"),
        /** The lookup failed internally and failed open. */
        ERROR("error"),
        /** L2 was never reached on this path (L1 short-circuit, legacy callers). */
        NOT_CONSULTED("not-consulted");

        private final String token;

        SemanticOutcome(String token) {
            this.token = token;
        }

        /** The X-Cache-Semantic wire value. */
        public String token() {
            return token;
        }
    }

    public static CacheResult miss() {
        return miss(SemanticOutcome.NOT_CONSULTED);
    }

    public static CacheResult miss(SemanticOutcome semantic) {
        return new CacheResult(false, "MISS", null, Double.NaN, semantic, Double.NaN, null);
    }

    public static CacheResult l1(ChatCompletionResponse response) {
        return new CacheResult(true, "HIT-L1", null, 1.0, SemanticOutcome.NOT_CONSULTED, Double.NaN, response);
    }

    public static CacheResult l2(Modality modality, double similarity, ChatCompletionResponse response) {
        return new CacheResult(true, "HIT-L2", modality, similarity, SemanticOutcome.CONSULTED, Double.NaN, response);
    }
}
