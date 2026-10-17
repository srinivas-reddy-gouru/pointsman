package dev.pointsman.gateway.routing.bandit;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * The facts a late rating needs in order to be attributed, carried BY the rating instead of held
 * for it (multi-instance slice B, finding M-2). This is the value; {@link DecisionEnvelopeSeal}
 * signs and verifies it.
 *
 * <p><b>Why it exists.</b> Correlation used to live only in {@code RewardReporter.recentDecisions},
 * an in-process Caffeine memo written by the instance that made the routing decision. Behind a
 * round-robin balancer a rating reaches that instance with probability 1/N and is otherwise
 * dropped, so at ten instances ninety percent of ratings vanished - and because the late-explicit
 * weight is {@code p/(1-p)}, the survivors were an arbitrary sample carrying up to ninety-nine
 * observations of weight each. The memo existed to avoid the learner's old server-side pending map
 * (invariant 7); it removed a cross-worker hazard there and reintroduced it as a cross-instance
 * hazard here. The envelope removes the state rather than sharing it, which is the same move
 * invariant 6 already makes for rewards: the id is self-describing on the wire.
 *
 * <p><b>Wire form:</b> {@code v3.<base64url payload>.<base64url signature>}. The payload is the
 * fields below joined by newline, in order, so the decision id can be read (never trusted) before
 * verification; the memo lookup that precedes verification uses it, and the memo carries its own
 * ownership check. Fields may not contain a newline; sealing refuses if one does.
 *
 * <p><b>It is SIGNED, not encrypted.</b> An HMAC authenticates without hiding: a client can decode
 * the payload and read the sampling key, the served arm, the provenance and the trace ids. All of
 * those are already disclosed by response headers on the same response. The owning key's row id is
 * deliberately NOT a field - it is an input to the signature instead (see the seal), so ownership
 * is enforced without disclosing an internal identifier.
 *
 * <p><b>v3 (17 Oct 2026): the decision time is its own field.</b> {@code issuedAtMs} is when the envelope was sealed
 * (after the provider answered) and bounds its validity; {@code decisionAtMs} is when the call started, the same
 * instant the deciding instance's memo records. A ts2 rating is identified by its decision time at the learner (its
 * payload hash and its history window), so the two routes must send the same one: before v3 the envelope route sent
 * the seal time and a retry that reached another instance was a 409 conflict, not a duplicate. The new prefix also
 * keeps a pre-v3 gateway in a mixed fleet from opening a ts2 envelope at all - it would have read {@code t:chat|ls=ts2}
 * as task type {@code chat|ls=ts2} and posted ts1 weighted evidence. A v2 envelope still opens until it expires, with
 * its seal time standing in for the decision time, which is what it always meant.
 */
public record DecisionEnvelope(String decisionId, String samplingKey, String armId,
                               String provenance, String traceId, String spanId,
                               boolean sampled, long issuedAtMs,
                               dev.pointsman.gateway.routing.strategy.DecisionContext decisionContext,
                               long decisionAtMs) {
    public DecisionEnvelope(String decisionId, String samplingKey, String armId, String provenance,
                            String traceId, String spanId, boolean sampled, long issuedAtMs) {
        this(decisionId, samplingKey, armId, provenance, traceId, spanId, sampled, issuedAtMs, null, issuedAtMs);
    }

    public DecisionEnvelope(String decisionId, String samplingKey, String armId, String provenance,
                            String traceId, String spanId, boolean sampled, long issuedAtMs,
                            dev.pointsman.gateway.routing.strategy.DecisionContext decisionContext) {
        this(decisionId, samplingKey, armId, provenance, traceId, spanId, sampled, issuedAtMs, decisionContext,
                issuedAtMs);
    }

    /** The wire prefix; a version so a later field change is a new prefix, not a silent reinterpretation. */
    public static final String VERSION = "v3";

    /** The previous prefix: still opened until its envelopes expire (no decision time; the seal time stands in). */
    static final String PREVIOUS = "v2";

    private static final String FIELD_SEPARATOR = "\n";

    /** Whether this string is shaped like an envelope at all - a bare decision id is not. */
    public static boolean looksLikeEnvelope(String submitted) {
        return submitted != null && (submitted.startsWith(VERSION + ".") || submitted.startsWith(PREVIOUS + ".")
                || submitted.startsWith("v1."));
    }

    /**
     * The decision id an envelope names, WITHOUT verifying it: only ever used to look in the local
     * memo, whose own ownership check is authoritative. Empty when the string is not an envelope or
     * its payload will not decode.
     */
    public static java.util.Optional<String> unverifiedDecisionId(String submitted) {
        return decodePayload(submitted).map(fields -> fields.length > 1 ? fields[1] : null)
                .filter(id -> id != null && !id.isBlank());
    }

    /** The signed part, as bytes. Package-private: only the seal composes a signature. */
    byte[] payloadBytes() {
        return String.join(FIELD_SEPARATOR,
                VERSION, decisionId, samplingKey, nullToEmpty(armId), nullToEmpty(provenance),
                nullToEmpty(traceId), nullToEmpty(spanId), Boolean.toString(sampled),
                Long.toString(issuedAtMs),
                decisionContext == null ? "" : decisionContext.schema(),
                decisionContext == null ? "" : decisionContext.taskType(),
                decisionContext == null ? "" : Double.toString(decisionContext.logPromptLength()),
                Long.toString(decisionAtMs)).getBytes(StandardCharsets.UTF_8);
    }

    /** True when no field would break the encoding (a newline would make the payload ambiguous). */
    boolean sealable() {
        for (String field : new String[] {decisionId, samplingKey, armId, provenance, traceId, spanId}) {
            if (field != null && field.contains(FIELD_SEPARATOR)) {
                return false;
            }
        }
        return decisionId != null && !decisionId.isBlank() && samplingKey != null
                && (decisionContext == null || ("lints-v1".equals(decisionContext.schema())
                    && decisionContext.taskType() != null && !decisionContext.taskType().contains(FIELD_SEPARATOR)
                    && Double.isFinite(decisionContext.logPromptLength())
                    && decisionContext.logPromptLength() >= 0 && decisionContext.logPromptLength() <= 64));
    }

    static String encode(byte[] payload, byte[] signature) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return VERSION + "." + encoder.encodeToString(payload) + "." + encoder.encodeToString(signature);
    }

    /** The payload's fields, or empty when the string is not a decodable envelope. */
    static java.util.Optional<String[]> decodePayload(String submitted) {
        return payloadOf(submitted).map(bytes ->
                new String(bytes, StandardCharsets.UTF_8).split(FIELD_SEPARATOR, -1));
    }

    static java.util.Optional<byte[]> payloadOf(String submitted) {
        return part(submitted, 1);
    }

    static java.util.Optional<byte[]> signatureOf(String submitted) {
        return part(submitted, 2);
    }

    private static java.util.Optional<byte[]> part(String submitted, int index) {
        if (!looksLikeEnvelope(submitted)) {
            return java.util.Optional.empty();
        }
        String[] parts = submitted.split("\\.", -1);
        if (parts.length != 3 || parts[index].isEmpty()) {
            return java.util.Optional.empty();
        }
        try {
            return java.util.Optional.of(Base64.getUrlDecoder().decode(parts[index]));
        } catch (IllegalArgumentException notBase64) {
            return java.util.Optional.empty();
        }
    }

    /** Rebuild the value from a payload whose signature has ALREADY been verified. */
    static java.util.Optional<DecisionEnvelope> fromVerifiedPayload(String[] fields) {
        boolean legacy = fields.length == 9 && "v1".equals(fields[0]);
        boolean previous = fields.length == 12 && PREVIOUS.equals(fields[0]);
        if (!legacy && !previous && (fields.length != 13 || !VERSION.equals(fields[0]))) {
            return java.util.Optional.empty();
        }
        long issuedAt;
        long decisionAt;
        try {
            issuedAt = Long.parseLong(fields[8]);
            decisionAt = legacy || previous ? issuedAt : Long.parseLong(fields[12]);
        } catch (NumberFormatException malformed) {
            return java.util.Optional.empty();
        }
        if (decisionAt > issuedAt) {
            return java.util.Optional.empty();   // a decision is made before its envelope is sealed, never after
        }
        dev.pointsman.gateway.routing.strategy.DecisionContext context = null;
        if (!legacy && !fields[9].isEmpty()) {
            try {
                double length = Double.parseDouble(fields[11]);
                if (!"lints-v1".equals(fields[9]) || fields[10].isBlank()
                        || !Double.isFinite(length) || length < 0 || length > 64) return java.util.Optional.empty();
                context = new dev.pointsman.gateway.routing.strategy.DecisionContext(fields[9], fields[10], length,
                        LinTSFeatures.vector(fields[10], length));
            } catch (IllegalArgumentException invalid) { return java.util.Optional.empty(); }
        }
        return java.util.Optional.of(new DecisionEnvelope(fields[1], fields[2],
                emptyToNull(fields[3]), emptyToNull(fields[4]), emptyToNull(fields[5]),
                emptyToNull(fields[6]), Boolean.parseBoolean(fields[7]), issuedAt, context, decisionAt));
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}
