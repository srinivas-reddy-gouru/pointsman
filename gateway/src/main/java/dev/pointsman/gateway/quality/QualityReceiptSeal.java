package dev.pointsman.gateway.quality;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * Signs and verifies {@link QualityReceipt}s: HMAC-SHA256 under a key derived from {@code pointsman.auth.pepper}
 * with its own domain-separation label, the same derivation {@code DecisionEnvelopeSeal} uses, so no new secret
 * and no rotation hazard is introduced.
 *
 * <p>The ORGANIZATION is bound, not carried in clear trust: the signature covers the payload and the organization
 * id, and verification recomputes it with the SUBMITTER's organization. A receipt from another organization fails
 * to verify, whatever its payload says. (A decision envelope binds the owning key instead, because only the caller
 * may rate its own answer; a quality receipt must verify for the organization's registered validator, which is a
 * different key.)
 *
 * <p>The receipt expires after {@code pointsman.quality.receipt-ttl-hours}: late evidence is accepted inside an
 * explicit, bounded window and refused after it.
 */
@Component
public class QualityReceiptSeal {

    private static final String LABEL = "pointsman/quality-receipt/v1";
    private static final String HMAC = "HmacSHA256";
    private static final byte BINDING = 0x1e;
    private static final int MAX_WIRE_CHARS = 4096;

    public enum Verdict { OK, NOT_A_RECEIPT, MALFORMED, BAD_SIGNATURE, EXPIRED }

    public record Opened(Verdict verdict, QualityReceipt receipt) {
        public boolean ok() {
            return verdict == Verdict.OK;
        }
    }

    private final byte[] key;
    private final long ttlMs;
    private final ObjectMapper json = new ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired
    public QualityReceiptSeal(@Value("${pointsman.auth.pepper:}") String pepper, QualityProperties props) {
        this(pepper, props.receiptTtlHours());
    }

    public QualityReceiptSeal(String pepper, long ttlHours) {
        this.key = pepper == null || pepper.isBlank() ? null : derive(pepper);
        this.ttlMs = ttlHours * 3_600_000L;
    }

    public boolean available() {
        return key != null;
    }

    public Optional<String> seal(QualityReceipt receipt) {
        if (key == null || receipt == null || !receipt.sealable()) {
            return Optional.empty();
        }
        try {
            byte[] payload = json.writeValueAsBytes(receipt);
            Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
            return Optional.of(QualityReceipt.WIRE_PREFIX + b64.encodeToString(payload) + "."
                    + b64.encodeToString(sign(payload, receipt.orgId())));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /** Verify as the submitting organization. */
    public Opened open(String wire, UUID submitterOrgId, long nowMs) {
        if (wire == null || !wire.startsWith(QualityReceipt.WIRE_PREFIX)) {
            return new Opened(Verdict.NOT_A_RECEIPT, null);
        }
        if (wire.length() > MAX_WIRE_CHARS) {
            return new Opened(Verdict.MALFORMED, null);
        }
        if (key == null || submitterOrgId == null) {
            return new Opened(Verdict.BAD_SIGNATURE, null);
        }
        String[] parts = wire.substring(QualityReceipt.WIRE_PREFIX.length()).split("\\.", -1);
        if (parts.length != 2) {
            return new Opened(Verdict.MALFORMED, null);
        }
        byte[] payload;
        byte[] signature;
        try {
            payload = Base64.getUrlDecoder().decode(parts[0]);
            signature = Base64.getUrlDecoder().decode(parts[1]);
        } catch (IllegalArgumentException e) {
            return new Opened(Verdict.MALFORMED, null);
        }
        if (!MessageDigest.isEqual(sign(payload, submitterOrgId), signature)) {
            return new Opened(Verdict.BAD_SIGNATURE, null);
        }
        QualityReceipt receipt;
        try {
            receipt = json.readValue(payload, QualityReceipt.class);
        } catch (java.io.IOException e) {
            return new Opened(Verdict.MALFORMED, null);
        }
        if (!receipt.sealable() || !submitterOrgId.equals(receipt.orgId())) {
            return new Opened(Verdict.MALFORMED, null);
        }
        long age = nowMs - receipt.issuedAtMs();
        if (age > ttlMs || age < -60_000L) {
            return new Opened(Verdict.EXPIRED, null);
        }
        return new Opened(Verdict.OK, receipt);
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

    private byte[] sign(byte[] payload, UUID orgId) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            mac.update(payload);
            mac.update(BINDING);
            mac.update(orgId.toString().getBytes(StandardCharsets.UTF_8));
            return mac.doFinal();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }
}
