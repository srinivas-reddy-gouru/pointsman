package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.cache.CacheProperties;
import dev.pointsman.gateway.cache.CacheResult;
import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.SemanticCache;
import dev.pointsman.gateway.cache.content.ContentPart;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * The cache pair-probe: "are these two prompts the same, to this cache?" — the one question an
 * operator tuning the threshold has, answered with the live pipeline's own machinery instead of
 * vibes. Text {@code a} plays the incoming request, text {@code b} the entry already in the cache.
 *
 * <h2>The guarantees (the dry-run's discipline, applied to the cache)</h2>
 * <ul>
 *   <li><b>Read-only.</b> No index upsert, no KNN query, no TTL refresh, no L1 touch, and this
 *       service holds no meter registry — a probe moves zero production cache counters and leaves
 *       zero entries behind ({@link SemanticCache#probePair}'s own contract).</li>
 *   <li><b>The real gates, in the live path's own order and vocabulary.</b> Min-length, embedder
 *       readiness, and the window guard run before any embedding, each verdict spelled with
 *       {@link CacheResult.SemanticOutcome}'s wire tokens (the {@code X-Cache-Semantic} header's
 *       vocabulary) and naming WHICH text fired it — {@code a} fails the read gate, {@code b}
 *       would never have been written.</li>
 *   <li><b>The verifier judges too.</b> A pair can clear cosine and still be rejected by the
 *       active verifier (lexical overlap) exactly as a live candidate would be — the probe
 *       reports both judgements separately so "close in embedding space but lexically foreign"
 *       is visible as itself, not folded into a bare miss.</li>
 *   <li><b>What it assumes, it discloses (FE copy).</b> A single similarity number presumes both
 *       requests share tenant, model, temperature, system prompt, and prior context — different
 *       contracts land in different L2 namespaces and never meet regardless of similarity.</li>
 * </ul>
 */
@Service
public class CacheProbeService {

    private final CacheProperties props;
    private final SemanticCache l2;

    public CacheProbeService(CacheProperties props, SemanticCache l2) {
        this.props = props;
        this.l2 = l2;
    }

    public ProbeResponse probe(String textA, String textB) {
        ContentPart a = new ContentPart.TextPart(textA);
        ContentPart b = new ContentPart.TextPart(textB);
        double threshold = l2.activeThreshold(Modality.TEXT);
        return new ProbeResponse(
                props.enabled(),
                textA.equals(textB),
                threshold,
                l2.verifierId(),
                l2.embedderFingerprint(),
                semanticVerdict(a, b, textA, textB, threshold));
    }

    /** The live read path's gate order (min-length → readiness → window), then the numbers. */
    private Semantic semanticVerdict(ContentPart a, ContentPart b,
                                     String textA, String textB, double threshold) {
        String tooShort = textA.length() < props.minPromptChars() ? "a"
                : textB.length() < props.minPromptChars() ? "b" : null;
        if (tooShort != null) {
            return Semantic.gate(CacheResult.SemanticOutcome.SKIPPED_SHORT, tooShort);
        }
        if (!l2.consultable(List.of(a))) {
            // absent, warming, or modality-disabled embedder — the live path misses the same way
            return Semantic.gate(CacheResult.SemanticOutcome.UNREADY, null);
        }
        if (!l2.fitsWindow(List.of(a))) {
            return Semantic.gate(CacheResult.SemanticOutcome.SKIPPED_WINDOW, "a");
        }
        if (!l2.fitsWindow(List.of(b))) {
            return Semantic.gate(CacheResult.SemanticOutcome.SKIPPED_WINDOW, "b");
        }
        SemanticCache.PairProbe pair = l2.probePair(a, b);
        boolean clears = pair.similarity() >= threshold;
        return new Semantic(CacheResult.SemanticOutcome.CONSULTED.token(), null,
                pair.similarity(), clears, pair.verifierAccepts(),
                clears && pair.verifierAccepts());
    }

    // ── wire shape ───────────────────────────────────────────────────────────────────

    public record ProbeResponse(
            @JsonProperty("cache_enabled") boolean cacheEnabled,
            boolean identical,                       // byte-identical → L1 serves (same contract)
            double threshold,
            String verification,                     // none | lexical | custom
            String embedder,                         // the live embedder fingerprint (space identity)
            Semantic semantic) { }

    /**
     * The semantic tier's verdict. {@code outcome} uses {@link CacheResult.SemanticOutcome}'s
     * wire tokens; every number after a gate that fired is {@code null}, never invented.
     */
    public record Semantic(
            String outcome,                          // consulted | skipped-short | skipped-window | unready
            @JsonProperty("gated_text") String gatedText,  // which text fired the gate: a | b | null
            Double similarity,
            @JsonProperty("clears_threshold") Boolean clearsThreshold,
            @JsonProperty("verifier_accepts") Boolean verifierAccepts,
            @JsonProperty("would_hit") Boolean wouldHit) {

        static Semantic gate(CacheResult.SemanticOutcome outcome, String gatedText) {
            return new Semantic(outcome.token(), gatedText, null, null, null, null);
        }
    }
}
