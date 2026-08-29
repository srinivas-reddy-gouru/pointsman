package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How a conversation is identified, and how long the pin lives.
 *
 * <p>The one that carries the design is {@link #M_THE_KEY_IS_THE_OPENING_TURN_NOT_THE_PRIOR_TURNS}.
 * Hashing "the prior turns, excluding the newest user message" is the obvious reading and it
 * produces a key that CHANGES every turn - turn two hashes {@code [u1,a1]}, turn three hashes
 * {@code [u1,a1,u2,a2]} - so every write would be looked up by nothing and affinity would silently
 * never hit. It would still pass any test that only asserted "a key was derived". The opening turn
 * is the one part of a conversation that does not move.
 */
class SessionAffinityKeyTest {

    private final SessionAffinity affinity = new SessionAffinity();

    /**
     * M-THE-KEY-IS-THE-OPENING-TURN-NOT-THE-PRIOR-TURNS. Three turns of one conversation, three
     * identical keys. Under a growing-prefix derivation these would be three different keys and
     * the feature would be dead on arrival while looking alive.
     */
    @Test
    void M_THE_KEY_IS_THE_OPENING_TURN_NOT_THE_PRIOR_TURNS() {
        String one = affinity.keyFor(conversation(1), "acme", null);
        String two = affinity.keyFor(conversation(2), "acme", null);
        String three = affinity.keyFor(conversation(3), "acme", null);

        assertThat(one).isNotNull().isEqualTo(two).isEqualTo(three);
    }

    /**
     * M-A-DIFFERENT-CONVERSATION-IS-A-DIFFERENT-KEY. The inverse that keeps the above from being
     * satisfied by a constant: two conversations that open differently must not share a pin.
     */
    @Test
    void M_A_DIFFERENT_CONVERSATION_IS_A_DIFFERENT_KEY() {
        assertThat(affinity.keyFor(opening("explain raft"), "acme", null))
                .isNotEqualTo(affinity.keyFor(opening("explain paxos"), "acme", null));
    }

    /**
     * M-THE-SYSTEM-PROMPT-IS-PART-OF-THE-IDENTITY. The same opening question under a different
     * answer contract is a different conversation - and the provider's cached prefix includes the
     * system message anyway, so sharing a pin across them would pin to a prefix that cannot hit.
     */
    @Test
    void M_THE_SYSTEM_PROMPT_IS_PART_OF_THE_IDENTITY() {
        ChatCompletionRequest terse = new ChatCompletionRequest("g", List.of(
                new ChatMessage("system", "Answer in one word."),
                new ChatMessage("user", "explain raft")), null, null, false);
        ChatCompletionRequest verbose = new ChatCompletionRequest("g", List.of(
                new ChatMessage("system", "Answer at length."),
                new ChatMessage("user", "explain raft")), null, null, false);

        assertThat(affinity.keyFor(terse, "acme", null))
                .isNotEqualTo(affinity.keyFor(verbose, "acme", null));
    }

    /**
     * M-TENANTS-NEVER-SHARE-A-PIN. A pin is a routing preference derived from message content, so
     * the tenant prefix is not optional - the same non-negotiable the cache key carries
     * (build-plan invariant 2).
     */
    @Test
    void M_TENANTS_NEVER_SHARE_A_PIN() {
        assertThat(affinity.keyFor(opening("explain raft"), "acme", null))
                .isNotEqualTo(affinity.keyFor(opening("explain raft"), "globex", null));
    }

    /**
     * M-THE-SESSION-HEADER-WINS. When the caller declares a session, that IS the conversation:
     * explicit, stable across an edited or branched history, and free to read. Two requests with
     * unrelated bodies under one session id share a key.
     */
    @Test
    void M_THE_SESSION_HEADER_WINS() {
        assertThat(affinity.keyFor(opening("explain raft"), "acme", "sess-1"))
                .isEqualTo(affinity.keyFor(opening("something else entirely"), "acme", "sess-1"))
                .isNotEqualTo(affinity.keyFor(opening("explain raft"), "acme", "sess-2"));
    }

    /**
     * M-AN-UNIDENTIFIABLE-REQUEST-HAS-NO-KEY. No user turn and no session id means there is no
     * conversation, and the honest answer is null rather than a key over an empty string - which
     * would put every such request into one shared pin.
     */
    @Test
    void M_AN_UNIDENTIFIABLE_REQUEST_HAS_NO_KEY() {
        ChatCompletionRequest systemOnly = new ChatCompletionRequest("g",
                List.of(new ChatMessage("system", "be helpful")), null, null, false);

        assertThat(affinity.keyFor(systemOnly, "acme", null)).isNull();
        assertThat(affinity.keyFor(null, "acme", null)).isNull();
    }

    // -- the map ---------------------------------------------------------------

    /**
     * M-A-PIN-EXPIRES-WITH-THE-PROVIDER-CACHE. Five minutes, because that is how long the thing
     * this feature exists to hit actually survives. A pin older than the provider's own prefix
     * expiry points at a cache that has already gone cold: honouring it buys nothing and costs the
     * strategy its choice.
     */
    @Test
    void M_A_PIN_EXPIRES_WITH_THE_PROVIDER_CACHE() {
        MovableClock clock = new MovableClock();
        SessionAffinity aged = new SessionAffinity(clock);
        aged.pin("k", "openai");

        clock.advance(Duration.ofMinutes(4));
        assertThat(aged.pinnedProvider("k")).isEqualTo("openai");

        clock.advance(Duration.ofMinutes(2));                 // past five
        assertThat(aged.pinnedProvider("k")).isNull();
        assertThat(aged.size()).isZero();                     // and the entry is gone, not just hidden
    }

    /**
     * M-THE-TTL-SLIDES-ON-EVERY-TURN. An ACTIVE conversation keeps its provider cache warm, so the
     * pin must live as long as the cache it protects rather than expiring mid-conversation. A fixed
     * TTL from first contact would drop a long conversation exactly when affinity is worth most.
     */
    @Test
    void M_THE_TTL_SLIDES_ON_EVERY_TURN() {
        MovableClock clock = new MovableClock();
        SessionAffinity aged = new SessionAffinity(clock);
        aged.pin("k", "openai");

        for (int turn = 0; turn < 10; turn++) {
            clock.advance(Duration.ofMinutes(4));
            assertThat(aged.pinnedProvider("k")).as("turn %d", turn).isEqualTo("openai");
            aged.pin("k", "openai");                          // the turn served: slide it
        }
    }

    /**
     * M-THE-MAP-IS-BOUNDED-AND-SWEEPS-FIRST. The sizing precedent is the vector memo that held 512
     * against a queue of 1000: a bound is only safe if it is derived from what it must cover. Here
     * a write past the bound sweeps expired entries first and only declines if the map is genuinely
     * full of LIVE pins - and declining to remember costs a cache miss, which is this component's
     * entire failure mode.
     */
    @Test
    void M_THE_MAP_IS_BOUNDED_AND_SWEEPS_FIRST() {
        MovableClock clock = new MovableClock();
        SessionAffinity aged = new SessionAffinity(clock);
        for (int i = 0; i < SessionAffinity.MAX_ENTRIES; i++) {
            aged.pin("k" + i, "openai");
        }
        assertThat(aged.size()).isEqualTo(SessionAffinity.MAX_ENTRIES);

        clock.advance(Duration.ofMinutes(6));                 // every pin is now expired
        aged.pin("fresh", "anthropic");                       // this write sweeps, then lands

        assertThat(aged.pinnedProvider("fresh")).isEqualTo("anthropic");
        assertThat(aged.size()).isEqualTo(1);
    }

    /**
     * M-A-FULL-MAP-OF-LIVE-PINS-DECLINES-RATHER-THAN-EVICTS. The residual, named. Evicting a live
     * pin to make room would cost some other conversation its warm prefix at random; declining
     * costs this one a single cache miss and nothing else. Neither is an error, and the request
     * still serves.
     */
    @Test
    void M_A_FULL_MAP_OF_LIVE_PINS_DECLINES_RATHER_THAN_EVICTS() {
        MovableClock clock = new MovableClock();
        SessionAffinity aged = new SessionAffinity(clock);
        for (int i = 0; i < SessionAffinity.MAX_ENTRIES; i++) {
            aged.pin("k" + i, "openai");
        }
        aged.pin("one-too-many", "anthropic");

        assertThat(aged.pinnedProvider("one-too-many")).isNull();      // declined
        assertThat(aged.pinnedProvider("k0")).isEqualTo("openai");     // nobody was evicted
        assertThat(aged.size()).isEqualTo(SessionAffinity.MAX_ENTRIES);
    }

    /**
     * M-AN-EXISTING-PIN-REFRESHES-EVEN-WHEN-FULL. The bound must not stop a conversation ALREADY
     * being tracked from sliding its TTL - that would expire long conversations under load, which
     * is precisely when affinity pays most.
     */
    @Test
    void M_AN_EXISTING_PIN_REFRESHES_EVEN_WHEN_FULL() {
        MovableClock clock = new MovableClock();
        SessionAffinity aged = new SessionAffinity(clock);
        for (int i = 0; i < SessionAffinity.MAX_ENTRIES; i++) {
            aged.pin("k" + i, "openai");
        }
        clock.advance(Duration.ofMinutes(4));
        aged.pin("k0", "openai");                             // the map is full; k0 is already in it
        clock.advance(Duration.ofMinutes(2));

        assertThat(aged.pinnedProvider("k0")).isEqualTo("openai");
    }

    // -- fixtures ---------------------------------------------------------------

    private static ChatCompletionRequest opening(String text) {
        return new ChatCompletionRequest("g", List.of(new ChatMessage("user", text)),
                null, null, false);
    }

    /** Turn {@code n} of one conversation: the same opening turn, with n-1 exchanges after it. */
    private static ChatCompletionRequest conversation(int turns) {
        List<ChatMessage> messages = new java.util.ArrayList<>();
        messages.add(new ChatMessage("user", "explain consistent hashing"));
        for (int i = 1; i < turns; i++) {
            messages.add(new ChatMessage("assistant", "answer " + i));
            messages.add(new ChatMessage("user", "follow-up " + i));
        }
        return new ChatCompletionRequest("g", messages, null, null, false);
    }

    /** A clock the test moves by hand - the refusal memory's own testing shape. */
    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-08-29T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        @Override public long millis() { return now.toEpochMilli(); }
    }
}
