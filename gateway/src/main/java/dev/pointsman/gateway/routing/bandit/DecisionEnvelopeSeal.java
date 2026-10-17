package dev.pointsman.gateway.routing.bandit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.UUID;

/**
 * Signs and verifies {@link DecisionEnvelope}s (M-2). One HMAC-SHA256 each way.
 *
 * <h2>The key, and why the pepper question settled the design</h2>
 * Derived from {@code pointsman.auth.pepper} under a domain-separation label, never used directly:
 * {@code HMAC-SHA256(pepper, "pointsman/decision-envelope/v1")}. No new secret, deliberately - a
 * dedicated one would need its own lifecycle and a two-key grace list, which is exactly the
 * rotation hazard the derivation avoids. The pepper itself is non-rotatable by the V36 ruling
 * ({@code PepperFingerprintGuard} refuses to boot on a mismatch), so there is no live window in
 * which a signature could be verified against a key that changed underneath it. In a deliberate
 * re-pepper the submitter's own API key stops authenticating before any rating could be sent, so
 * the ratings a key change costs are ones that could never have been submitted.
 *
 * <h2>The owning key is BOUND, not carried</h2>
 * The signature covers the payload AND the owning key's row id, but the row id is not a payload
 * field. Verification recomputes the signature with the SUBMITTER's key id, so a rating from
 * anyone but the caller who made the decision simply fails to verify - the NEW-1 anti-poisoning
 * ownership check, enforced by construction and with no internal identifier disclosed. An
 * anonymous decision has no owner and is never sealed; an anonymous submitter can never verify.
 *
 * <h2>Age</h2>
 * The envelope carries its own issue time and is refused beyond the decision memory's TTL
 * ({@code pointsman.bandit.decision-memory-ttl-min}), so removing the in-process memo does not
 * quietly make a rating valid forever. Stateless, so no clock but this instance's is consulted.
 */
@Component
public class DecisionEnvelopeSeal {

    private static final Logger log = LoggerFactory.getLogger(DecisionEnvelopeSeal.class);

    private static final String LABEL = "pointsman/decision-envelope/v1";
    private static final String HMAC = "HmacSHA256";
    /** Separates the payload from the bound key id, so no payload can impersonate a different owner. */
    private static final byte BINDING = 0x1e;

    /** What opening an envelope concluded - each outcome counts differently at the caller. */
    public enum Verdict { OK, NOT_AN_ENVELOPE, MALFORMED, BAD_SIGNATURE, EXPIRED }

    /** The verdict and, when {@link Verdict#OK}, the facts. */
    public record Opened(Verdict verdict, DecisionEnvelope envelope) {
        public boolean ok() {
            return verdict == Verdict.OK;
        }
    }

    private final byte[] key;
    private final long ttlMs;

    public DecisionEnvelopeSeal(@Value("${pointsman.auth.pepper:}") String pepper,
                               @Value("${pointsman.bandit.decision-memory-ttl-min:15}") long ttlMin) {
        this.ttlMs = ttlMin * 60_000L;
        this.key = pepper == null || pepper.isBlank() ? null : derive(pepper);
        if (this.key == null) {
            // ApiKeyFactory already refuses to start without a pepper, so this is a unit fixture:
            // no key, no envelope, and correlation falls back to the local memo exactly as before.
            log.debug("no pepper configured - decision envelopes are not sealed on this instance");
        }
    }

    private static byte[] derive(String pepper) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(pepper.getBytes(StandardCharsets.UTF_8), HMAC));
            return mac.doFinal(LABEL.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    /** Whether this instance can seal at all (a pepper is configured). */
    public boolean available() {
        return key != null;
    }

    /**
     * Seal the decision for the key that made it. Empty when there is no owner (an anonymous
     * decision is never rewardable), no pepper, or a field that would break the encoding.
     */
    public Optional<String> seal(DecisionEnvelope envelope, UUID ownerKeyId) {
        if (key == null || ownerKeyId == null || envelope == null || !envelope.sealable()) {
            return Optional.empty();
        }
        byte[] payload = envelope.payloadBytes();
        return Optional.of(DecisionEnvelope.encode(payload, sign(payload, ownerKeyId)));
    }

    /** Package-private, for the compatibility tests: an exact payload signed under an exact prefix (a v2 envelope as a
     *  pre-v3 instance sealed it). */
    String sealPayload(String version, byte[] payload, UUID ownerKeyId) {
        java.util.Base64.Encoder encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        return version + "." + encoder.encodeToString(payload) + "." + encoder.encodeToString(sign(payload, ownerKeyId));
    }

    /**
     * Verify what a rating submitted, as the submitting key. The signature is recomputed with the
     * SUBMITTER's id: only the key that made the decision can produce a match.
     */
    public Opened open(String submitted, UUID submitterKeyId) {
        if (!DecisionEnvelope.looksLikeEnvelope(submitted)) {
            return new Opened(Verdict.NOT_AN_ENVELOPE, null);
        }
        if (key == null || submitterKeyId == null) {
            return new Opened(Verdict.BAD_SIGNATURE, null);   // nothing to verify with, or nobody to verify as
        }
        Optional<byte[]> payload = DecisionEnvelope.payloadOf(submitted);
        Optional<byte[]> signature = DecisionEnvelope.signatureOf(submitted);
        if (payload.isEmpty() || signature.isEmpty()) {
            return new Opened(Verdict.MALFORMED, null);
        }
        if (!MessageDigest.isEqual(sign(payload.get(), submitterKeyId), signature.get())) {
            return new Opened(Verdict.BAD_SIGNATURE, null);
        }
        Optional<DecisionEnvelope> opened = DecisionEnvelope.decodePayload(submitted)
                .flatMap(DecisionEnvelope::fromVerifiedPayload);
        if (opened.isEmpty()) {
            return new Opened(Verdict.MALFORMED, null);
        }
        long age = System.currentTimeMillis() - opened.get().issuedAtMs();
        if (age > ttlMs || age < -ttlMs) {
            return new Opened(Verdict.EXPIRED, null);
        }
        return new Opened(Verdict.OK, opened.get());
    }

    private byte[] sign(byte[] payload, UUID ownerKeyId) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            mac.update(payload);
            mac.update(BINDING);
            mac.update(ownerKeyId.toString().getBytes(StandardCharsets.UTF_8));
            return mac.doFinal();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }
}
