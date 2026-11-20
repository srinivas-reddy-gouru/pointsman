package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which provider a conversation is already talking to - the memory that lets a provider-side
 * PROMPT CACHE actually hit.
 *
 * <h2>Why this exists</h2>
 * Every major vendor now bills a cached prompt prefix at a fraction of input, and this registry
 * already models that ({@code ModelEntry.cacheReadPer1k} / {@code cacheWritePer1k}). But the cache
 * lives on the PROVIDER's side, so it only pays when consecutive turns of one conversation reach
 * the same provider. Without affinity a multi-turn conversation re-rolls its provider every turn
 * and the prefix is cold every time: the gateway prices a mechanism it cannot use.
 *
 * <h2>The same class of thing as the refusal memory, deliberately</h2>
 * In-memory, advisory, fail-open, bounded, with a TTL derived from the thing itself rather than a
 * configured guess - the shape {@code ModelRuleRefusalMemory} established. Losing an entry costs a
 * cache MISS, never a wrong answer: the pin is only ever consulted to break a tie in favour of a
 * candidate the filters already approved. Nothing here can make a request fail, and nothing here
 * is enforcement.
 *
 * <h2>The TTL is the provider cache's own lifetime</h2>
 * {@value #TTL_MILLIS} ms - five minutes, sliding on every turn. That is not a tuning guess: it is
 * how long the thing this feature exists to hit actually survives. OpenAI and Anthropic both expire
 * an idle prompt prefix in roughly five minutes, so a pin older than that points at a provider
 * whose cache has already gone cold - honouring it would buy nothing while costing the strategy its
 * choice. Shorter and long conversations lose affinity mid-flight; longer and the map holds pins
 * that can no longer pay. Sliding rather than fixed because an ACTIVE conversation keeps its
 * provider cache warm, so the pin should live exactly as long as the cache it is protecting.
 *
 * <h2>The bound is sized against something, not picked</h2>
 * {@value #MAX_ENTRIES} entries. The sizing precedent is the vector memo that held 512 while the
 * queue it fed held 1000 (a0629cf5): a bound that is not derived from the thing it must cover is a
 * defect waiting for a burst. Here the thing to cover is the pessimal case - a fully saturated
 * instance serving nothing but SINGLE-TURN traffic, where every request writes a pin that is never
 * read. {@code docs/project/record/perf-baseline.md} measures saturation on the reference host at 100 RPS, and the
 * Default TTL is 300 seconds, so 30 000 live pins is the worst case; {@value #MAX_ENTRIES} sits above it
 * with slack. At roughly 200 bytes per entry that is about 6 MB against the baseline's
 * {@code -Xmx512m}. Past the bound a write sweeps expired entries first (writes are already off the
 * decisive path), and only if the sweep frees nothing does it decline to add - declining to
 * remember is a cache miss, which is this component's whole failure mode.
 *
 * <h2>What it is NOT</h2>
 * Not a session store, not shared across instances, not durable. Two gateway instances behind a
 * load balancer keep independent pins, so a conversation that lands on both gets one cold prefix per
 * instance rather than one per turn - still strictly better than today, and a shared store is the
 * v0.2 question rather than this slice's.
 */
@Component
public class SessionAffinity {

    /** Default affinity lifetime; configurable independently of provider-side prompt cache expiry. */
    static final long TTL_MILLIS = 300_000L;

    /** 100 RPS saturation (docs/project/record/perf-baseline.md) times the 300s TTL, plus slack. See the javadoc. */
    static final int MAX_ENTRIES = 32_768;

    private record Pin(String providerName, long expiresAt) { }

    private final ConcurrentHashMap<String, Pin> pins = new ConcurrentHashMap<>();
    private final Clock clock;
    private final int maxEntries;
    private final long ttlMillis;

    public SessionAffinity() {
        this(Clock.systemUTC());
    }

    public SessionAffinity(Clock clock) { this(clock, MAX_ENTRIES, TTL_MILLIS); }

    public SessionAffinity(Clock clock, int maxEntries, long ttlMillis) {
        if (maxEntries < 1 || ttlMillis < 1)
            throw new IllegalArgumentException("pointsman.routing.affinity max-entries and ttl-ms must be positive");
        this.clock = clock;
        this.maxEntries = maxEntries;
        this.ttlMillis = ttlMillis;
    }

    /**
     * The wired shape: the same store plus the bound's observable. The gauge is the instrument that
     * makes {@link #MAX_ENTRIES} falsifiable - the sizing above is a derivation from a measured
     * saturation point, and a derivation that nothing reports is a guess with a paragraph attached.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public SessionAffinity(io.micrometer.core.instrument.MeterRegistry meters,
            @org.springframework.beans.factory.annotation.Value("${pointsman.routing.affinity.max-entries:32768}") int maxEntries,
            @org.springframework.beans.factory.annotation.Value("${pointsman.routing.affinity.ttl-ms:300000}") long ttlMillis) {
        this(Clock.systemUTC(), maxEntries, ttlMillis);
        io.micrometer.core.instrument.Gauge.builder("pointsman.affinity.pins", this::size)
                .description("Live conversation-to-provider pins, against the " + maxEntries
                        + "-entry bound. Sustained saturation here means the bound is undersized "
                        + "for this deployment's conversation rate, not that anything is wrong.")
                .register(meters);
    }

    // -- identity ---------------------------------------------------------------

    /**
     * The conversation this request belongs to, or null when there is no conversation to speak of.
     *
     * <p><b>The caller-declared session id wins when present.</b> It is explicit, it is stable
     * across an edited or branched conversation, and it costs nothing to read. Most OpenAI-shaped
     * clients send none, because the OpenAI wire has no session concept - which is the case this
     * method exists for.
     *
     * <p><b>The body-derived identity is the FIRST user turn, not the prior turns.</b> That
     * difference is the whole correctness of the feature, and it is easy to get wrong. Hashing the
     * prior turns - everything before the newest user message - produces a key that CHANGES every
     * turn: turn two hashes {@code [u1, a1]}, turn three hashes {@code [u1, a1, u2, a2]}. The write
     * from turn two would be looked up by nothing, and affinity would silently never hit while
     * every unit test that only checks "a key was derived" still passed. The first user turn is the
     * one part of a conversation that does not move, so it is what identifies it.
     *
     * <p>Cost: one string build plus one SHA-256 over the first user turn and the system prompt -
     * bounded by the opening turn rather than growing with the conversation, and unchanged on turn
     * fifty. Single-digit microseconds against a provider call measured in seconds. The cache's
     * {@code ContentExtractor} was the obvious thing to reuse and is deliberately not reused: every
     * quantity it computes is either the LATEST turn ({@code extractQuery}) or a GROWING prefix
     * ({@code conversationPrefix}), and neither is stable across turns. Reusing the machinery would
     * have meant reusing exactly the mistake above.
     *
     * <p>A tenant prefix is not optional. A pin is a routing preference derived from message
     * content, and two tenants who open with the same words must not share one.
     */
    public String keyFor(ChatCompletionRequest request, String tenantId, String sessionId) {
        String tenant = tenantId == null || tenantId.isBlank() ? "_anon" : tenantId;
        if (sessionId != null && !sessionId.isBlank()) {
            return tenant + "|s|" + sessionId;
        }
        if (request == null || request.messages() == null || request.messages().isEmpty()) {
            return null;
        }
        StringBuilder anchor = new StringBuilder();
        String firstUser = null;
        for (ChatMessage m : request.messages()) {
            String role = m.role() == null ? "" : m.role().trim().toLowerCase(java.util.Locale.ROOT);
            if ("system".equals(role) || "developer".equals(role)) {
                // The answer contract is part of the conversation's identity: the same opening
                // question under a different system prompt is a different conversation, and the
                // provider's cached prefix includes the system message anyway.
                anchor.append("s:").append(norm(m.content())).append('\n');
            } else if (firstUser == null && "user".equals(role)) {
                firstUser = norm(m.content());
            }
        }
        if (firstUser == null || firstUser.isEmpty()) {
            return null;   // nothing a caller said: no conversation to identify
        }
        anchor.append("u:").append(firstUser);
        return tenant + "|c|" + sha256Hex(anchor.toString());
    }

    /**
     * Whether this request is a CONTINUATION rather than an opening turn.
     *
     * <p>An opening turn has no prior provider to stay with, so it falls straight through to the
     * configured strategy - the common case, and deliberately not an error path. It still WRITES a
     * pin once it is served, which is what makes turn two able to find one. A caller-declared
     * session is always treated as a continuation candidate: the caller said these requests belong
     * together, and their first request simply finds no pin and falls through the same way.
     */
    public static boolean isContinuation(ChatCompletionRequest request, String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            return true;
        }
        if (request == null || request.messages() == null) {
            return false;
        }
        return request.messages().stream()
                .anyMatch(m -> m.role() != null && "assistant".equalsIgnoreCase(m.role().trim()));
    }

    // -- the map ----------------------------------------------------------------

    /** The provider this conversation is already talking to, or null. Expired pins are dropped
     *  lazily here, so the read stays one map lookup. */
    public String pinnedProvider(String key) {
        if (key == null) {
            return null;
        }
        Pin pin = pins.get(key);
        if (pin == null) {
            return null;
        }
        if (clock.millis() >= pin.expiresAt()) {
            pins.remove(key, pin);
            return null;
        }
        return pin.providerName();
    }

    /**
     * Remembers that this conversation is talking to {@code providerName}, sliding the TTL.
     *
     * <p>Called with the provider that ACTUALLY SERVED, never the one the strategy decided: if the
     * ladder fell over to a sibling, the warm prefix is on the sibling and pinning the arm that
     * failed would send the next turn somewhere with a cold cache and, most likely, a cooldown.
     */
    public void pin(String key, String providerName) {
        if (key == null || providerName == null) {
            return;
        }
        long expiry = Math.addExact(clock.millis(), ttlMillis);
        if (pins.size() >= maxEntries && !pins.containsKey(key)) {
            sweep();
            if (pins.size() >= maxEntries) {
                return;   // full of live pins: decline to remember, which costs one cache miss
            }
        }
        pins.put(key, new Pin(providerName, expiry));
    }

    private void sweep() {
        long now = clock.millis();
        pins.values().removeIf(pin -> pin.expiresAt() <= now);
    }

    /** Live pin count - the gauge's source and the bound's observable. */
    public int size() {
        return pins.size();
    }

    // -- helpers ----------------------------------------------------------------

    private static String norm(String content) {
        return content == null ? "" : content.trim().replaceAll("\\s+", " ");
    }

    private static String sha256Hex(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);   // mandated by the JLS
        }
    }
}
