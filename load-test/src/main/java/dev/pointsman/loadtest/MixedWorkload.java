package dev.pointsman.loadtest;

import com.fasterxml.jackson.core.JsonProcessingException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * THE MIXED WORKLOAD: what each cohort sends, how it reads, and whether its behaviour ACTUALLY HAPPENED.
 *
 * <p>A mixed soak that only configures cohorts proves nothing about them: a "cancellation" cohort whose responses all
 * completed before the cancel landed, or a "cache hit" cohort that never hit, would still report its share. So every
 * outcome is classified by {@link #exercised}: the cohort's defining behaviour observed from the client's side (a
 * cache header, a stream read to its terminator, a disconnect after the first chunk, an abort before any response).
 * The soak gates on those observations; the reconciliation checks each cohort's accounting against the gateway's
 * documented settlement rules.
 *
 * <p>Pure functions only - no network, no state - so the choices a run makes are testable without a gateway.
 */
final class MixedWorkload {

    /** The group names the adaptive packet's gateway configuration declares (SPRING_APPLICATION_JSON in the driver). */
    static final String BALANCED_GROUP = SoakScenario.env("SOAK_BALANCED_GROUP", "load-bal");
    static final String COST_GROUP = SoakScenario.env("SOAK_COST_GROUP", "load-cost");

    /** The cohort code rides in the client request id, which only allows [A-Za-z0-9._-]. */
    enum Cohort {
        /** Non-streaming, unique prompt: the full upstream path. */
        SYNC("syn"),
        /** Non-streaming, one of a small fixed prompt set at temperature 0: served from the cache once warm. */
        HIT("hit"),
        /** Streaming, read promptly to [DONE]. */
        SSE("sse"),
        /** Streaming, read with a pause before every line: a slow consumer. */
        SSE_SLOW("ssl"),
        /** Streaming, disconnected after the first content chunk. */
        SSE_CANCEL("ssc"),
        /** Non-streaming, aborted by the client before the provider could have answered. */
        SYNC_CANCEL("syc"),
        /** Non-streaming, a prompt of several thousand characters. */
        LARGE("big"),
        // The adaptive packet (accountable-bandit campaign, 17 Oct 2026). Appended AFTER every reviewed cohort so a
        // reviewed mix, which gives these 0%, keeps its exact slot assignment (pick walks declaration order).
        /** Non-streaming, unique prompt, through the BALANCED bandit group (learner rewards; may be rated). */
        GRP_BAL("gbl"),
        /** Non-streaming, unique prompt, through the COST group: one model behind two providers. */
        GRP_COST("gco"),
        /** Streaming GRP_BAL, read promptly to [DONE]. */
        SSE_GRP_BAL("sgb"),
        /** Streaming GRP_COST, read promptly to [DONE]. */
        SSE_GRP_COST("sgc");

        final String code;

        Cohort(String code) {
            this.code = code;
        }

        boolean streaming() {
            return this == SSE || this == SSE_SLOW || this == SSE_CANCEL || this == SSE_GRP_BAL || this == SSE_GRP_COST;
        }

        /** The model the cohort requests: a group name for the group cohorts, the one stub model otherwise. */
        String model() {
            return switch (this) {
                case GRP_BAL, SSE_GRP_BAL -> BALANCED_GROUP;
                case GRP_COST, SSE_GRP_COST -> COST_GROUP;
                default -> "gpt-load";
            };
        }

        boolean balanced() {
            return this == GRP_BAL || this == SSE_GRP_BAL;
        }

        static Cohort named(String name) {
            for (Cohort c : values()) {
                if (c.name().toLowerCase(Locale.ROOT).equals(name) || c.code.equals(name)) return c;
            }
            throw new IllegalArgumentException("unknown cohort '" + name + "'; known: sync, hit, sse, sse_slow, "
                    + "sse_cancel, sync_cancel, large, grp_bal, grp_cost, sse_grp_bal, sse_grp_cost");
        }

        static Cohort ofCode(String code) {
            for (Cohort c : values()) if (c.code.equals(code)) return c;
            return null;
        }
    }

    /** Shares in percent, summing to exactly 100, in declaration order. */
    record Mix(Map<Cohort, Integer> shares) {
        Mix {
            shares = java.util.Collections.unmodifiableMap(new EnumMap<>(shares));
        }

        int share(Cohort c) {
            return shares.getOrDefault(c, 0);
        }

        @Override
        public String toString() {
            StringBuilder s = new StringBuilder();
            shares.forEach((c, p) -> s.append(s.isEmpty() ? "" : ",").append(c.name().toLowerCase(Locale.ROOT))
                    .append('=').append(p));
            return s.toString();
        }
    }

    /** "sync=45,hit=15,sse=20,sse_slow=5,sse_cancel=5,sync_cancel=5,large=5". Refuses anything not summing to 100. */
    static Mix parse(String spec) {
        Map<Cohort, Integer> shares = new LinkedHashMap<>();
        int total = 0;
        for (String part : spec.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int eq = p.indexOf('=');
            if (eq < 1) throw new IllegalArgumentException("mix entry '" + p + "' is not name=percent");
            Cohort cohort = Cohort.named(p.substring(0, eq).trim().toLowerCase(Locale.ROOT));
            int pct = Integer.parseInt(p.substring(eq + 1).trim());
            if (pct < 0) throw new IllegalArgumentException("negative share for " + cohort);
            if (shares.containsKey(cohort)) throw new IllegalArgumentException("cohort " + cohort + " named twice");
            shares.put(cohort, pct);
            total += pct;
        }
        if (total != 100) throw new IllegalArgumentException("mix shares sum to " + total + ", not 100: " + spec);
        return new Mix(shares);
    }

    /**
     * Deterministic and evenly interleaved: request n lands in slot (n * 37) mod 100, and 37 is coprime to 100, so
     * every hundred consecutive requests visit every slot once and a cohort's requests are spread through time and
     * across both replicas rather than arriving in a block.
     */
    static Cohort pick(Mix mix, long n) {
        int slot = (int) Math.floorMod(n * 37, 100L);
        int upper = 0;
        for (Cohort c : Cohort.values()) {
            upper += mix.share(c);
            if (slot < upper) return c;
        }
        throw new IllegalStateException("mix does not cover slot " + slot);
    }

    /** Several thousand characters of disjoint words: enough to exceed the MiniLM window, far below the body limit. */
    static final int LARGE_PROMPT_WORDS = Integer.parseInt(SoakScenario.env("SOAK_LARGE_PROMPT_WORDS", "1200"));

    static String prompt(Cohort cohort, long n) {
        return switch (cohort) {
            case HIT -> SoakScenario.repeatPrompt(Math.floorMod(n, 50L));
            case LARGE -> largePrompt(n);
            default -> SoakScenario.randomPrompt(n);
        };
    }

    static String largePrompt(long n) {
        java.util.Random rng = new java.util.Random(n * 40503L + 17);
        StringBuilder sb = new StringBuilder("soak-large ");
        for (int i = 0; i < LARGE_PROMPT_WORDS; i++) sb.append('w').append(rng.nextInt(50_000)).append(' ');
        return sb.toString().trim();
    }

    static String body(Cohort cohort, long n) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", cohort.model());
        body.put("temperature", 0.0);
        body.put("messages", List.of(Map.of("role", "user", "content", prompt(cohort, n))));
        if (cohort.streaming()) body.put("stream", true);
        try {
            return SoakScenario.JSON.writeValueAsString(body);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** What reading a stream observed. */
    record StreamRead(int chunks, boolean done, boolean cancelled) {
        static final StreamRead NONE = new StreamRead(0, false, false);
    }

    /**
     * Reads an SSE body line by line. Counts `data:` events other than [DONE]. {@code SSE_CANCEL} stops after the
     * first event carrying content and closes the stream (the client's disconnect); {@code SSE_SLOW} sleeps before
     * each line. The caller owns the stream; this closes it on every path.
     */
    static StreamRead readStream(InputStream in, Cohort cohort, long slowPauseMillis) throws IOException {
        int chunks = 0;
        boolean done = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while (true) {
                if (cohort == Cohort.SSE_SLOW && slowPauseMillis > 0) {
                    try {
                        Thread.sleep(slowPauseMillis);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted while reading slowly", e);
                    }
                }
                line = reader.readLine();
                if (line == null) break;
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.equals("[DONE]")) {
                    done = true;
                    break;
                }
                chunks++;
                if (cohort == Cohort.SSE_CANCEL && data.contains("\"content\"")) {
                    return new StreamRead(chunks, false, true);   // try-with-resources closes: the disconnect
                }
            }
        }
        return new StreamRead(chunks, done, false);
    }

    /**
     * Whether the cohort's DEFINING behaviour was observed, from the client's side alone.
     *
     * @param status   HTTP status, or -1 when no response arrived
     * @param xCache   the X-Cache header, or "(absent)"
     * @param aborted  the client aborted a non-streaming request before any response
     */
    static boolean exercised(Cohort cohort, int status, String xCache, StreamRead stream, boolean aborted) {
        return switch (cohort) {
            case SYNC, LARGE -> status == 200;
            case HIT -> status == 200 && xCache.startsWith("HIT");
            case SSE, SSE_SLOW, SSE_GRP_BAL, SSE_GRP_COST -> status == 200 && stream.done() && stream.chunks() >= 2;
            case GRP_BAL, GRP_COST -> status == 200;
            case SSE_CANCEL -> status == 200 && stream.cancelled() && !stream.done() && stream.chunks() >= 1;
            case SYNC_CANCEL -> aborted && status == -1;
        };
    }

    /**
     * The least share of a cohort's measured requests that must show its behaviour. Deliberately explicit, and never
     * to be lowered to make a run pass: HIT allows its fifty cold prompts per replica tier; SYNC_CANCEL allows the rare
     * provider answer that beats the abort (the stub's median delay is 250 ms, the abort fires at 100 ms).
     */
    static double minimumExercisedShare(Cohort cohort) {
        return switch (cohort) {
            case HIT -> 0.90;
            case SYNC_CANCEL -> 0.95;
            default -> 0.99;
        };
    }

    /** Per-cohort gate over the measured phase; null when every configured cohort was exercised. */
    static String cohortFailure(Mix mix, Map<Cohort, long[]> requestsAndExercised) {
        StringBuilder problems = new StringBuilder();
        for (Cohort c : Cohort.values()) {
            if (mix.share(c) == 0) continue;
            long[] counts = requestsAndExercised.getOrDefault(c, new long[2]);
            long requests = counts[0];
            long exercised = counts[1];
            String problem = null;
            if (requests == 0) {
                problem = c.name().toLowerCase(Locale.ROOT) + " had no measured requests";
            } else if (exercised < Math.ceil(requests * minimumExercisedShare(c))) {
                problem = "%s exercised %d of %d (need %.0f%%)".formatted(c.name().toLowerCase(Locale.ROOT),
                        exercised, requests, minimumExercisedShare(c) * 100);
            }
            if (problem != null) problems.append(problems.isEmpty() ? "" : "; ").append(problem);
        }
        return problems.isEmpty() ? null : problems.toString();
    }

    private MixedWorkload() {
    }
}
