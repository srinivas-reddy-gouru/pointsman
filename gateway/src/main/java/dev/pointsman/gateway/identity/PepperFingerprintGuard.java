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
 * <p><b>On a fresh database (M-6):</b> the first instance to insert wins and every other instance
 * verifies against that row rather than overwriting it. Before multi-instance slice C this was
 * last-write-wins, which left the guard fully effective on an established database and BLIND on an
 * empty one - the exact window in which a fleet is most likely to be started with a mismatched
 * pepper, and in which the mismatched instance could already have passed this check.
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
            // M-6: on a FRESH database every instance saw an empty row and wrote its own
            // fingerprint at primary key 1. Harmless when they all carry the same pepper - but
            // this guard exists precisely for the case where they do not, and last-write-wins
            // meant the mismatched instance had already passed. FIRST write wins now, and
            // everyone else VERIFIES against it: the insert either succeeds (this instance is the
            // first) or violates the primary key, and the loser re-reads the winner's row and
            // falls through to the same comparison an established database gets. The guard is no
            // longer blind on an empty database.
            try {
                store.save(new PepperFingerprint(current));   // first use: record, never refuse
                log.info("Stored the pepper fingerprint (first use).");
                return;
            } catch (org.springframework.dao.DataIntegrityViolationException raced) {
                stored = store.findById(1);
                if (stored.isEmpty()) {
                    throw raced;   // not the race: something else rejected the write
                }
                log.info("Another instance stored the pepper fingerprint first; verifying against it.");
            }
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
