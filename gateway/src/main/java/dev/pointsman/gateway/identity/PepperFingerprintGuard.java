package dev.pointsman.gateway.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;

/**
 * The pepper's diagnostic (V36): a wrong pepper would otherwise be a SILENT mass refusal -
 * every key fails to verify and nothing points at the cause. This guard stores a fingerprint of
 * the pepper at first use and refuses to start when it no longer matches, naming the property.
 *
 * <p>The fingerprint is a one-way SHA-256 of the pepper: it reveals nothing about the pepper
 * itself (there is no salt to bother with - the pepper is high-entropy configuration, not a
 * human secret), it only answers "is this the same one as before".
 *
 * <p>This is a DIAGNOSTIC, not rotation machinery: there is deliberately no way to re-pepper
 * existing keys. If a pepper change is genuinely intended (accepting that every existing key is
 * void), the operator's path is to delete the {@code pepper_fingerprint} row deliberately - the
 * refusal says so.
 */
@Component
public class PepperFingerprintGuard implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(PepperFingerprintGuard.class);

    private final PepperFingerprintRepository store;
    private final String pepper;

    public PepperFingerprintGuard(PepperFingerprintRepository store,
                                  @Value("${pointsman.auth.pepper:}") String pepper) {
        this.store = store;
        this.pepper = pepper;
    }

    @Override
    public void afterPropertiesSet() {
        // A blank pepper never reaches here in a real boot - ApiKeyFactory refuses first.
        if (pepper == null || pepper.isBlank()) {
            return;
        }
        String current = fingerprintOf(pepper);
        Optional<PepperFingerprint> stored = store.findById(1);
        if (stored.isEmpty()) {
            store.save(new PepperFingerprint(current));   // first use: record, never refuse
            log.info("Stored the pepper fingerprint (first use).");
            return;
        }
        if (!MessageDigest.isEqual(stored.get().getFingerprint().getBytes(StandardCharsets.UTF_8),
                current.getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalStateException("pointsman.auth.pepper does not match the pepper this "
                    + "database's keys were hashed with - EVERY key would fail to verify. If the "
                    + "change is genuinely intended (voiding every existing key), delete the "
                    + "pepper_fingerprint row deliberately and restart.");
        }
    }

    static String fingerprintOf(String pepper) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(pepper.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
