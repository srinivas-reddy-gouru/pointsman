package dev.pointsman.gateway.guardrail.detect;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * High-confidence regex detectors for credentials/secrets — the right tool for this category (known
 * prefixes + structure), as used by truffleHog / gitleaks / detect-secrets. Deliberately conservative
 * (specific prefixes) to avoid false positives; broad-entropy scanning is out of scope for v0.1.
 *
 * <p>{@link #detect} returns the <em>label</em> of the matched secret type, never the value, so callers
 * never log or echo the credential itself.
 */
public final class SecretPatterns {

    private record Detector(String label, Pattern pattern) { }

    private static final List<Detector> DETECTORS = List.of(
            // anthropic first: its sk-ant- prefix is a more specific case of the openai sk- pattern.
            new Detector("anthropic-api-key", Pattern.compile("\\bsk-ant-[A-Za-z0-9_-]{20,}\\b")),
            new Detector("openai-api-key", Pattern.compile("\\bsk-(proj-)?[A-Za-z0-9_-]{20,}\\b")),
            new Detector("aws-access-key-id", Pattern.compile("\\b(AKIA|ASIA)[0-9A-Z]{16}\\b")),
            new Detector("google-api-key", Pattern.compile("\\bAIza[0-9A-Za-z_-]{35}\\b")),
            new Detector("github-token", Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{36,}\\b")),
            new Detector("slack-token", Pattern.compile("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b")),
            new Detector("jwt", Pattern.compile("\\beyJ[A-Za-z0-9_-]{10,}\\.eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b")),
            new Detector("private-key-block",
                    Pattern.compile("-----BEGIN (?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY-----")));

    private SecretPatterns() { }

    /** @return the label of the first secret type found in {@code text}, or empty if none. */
    public static Optional<String> detect(String text) {
        if (text == null || text.isEmpty()) {
            return Optional.empty();
        }
        for (Detector d : DETECTORS) {
            if (d.pattern().matcher(text).find()) {
                return Optional.of(d.label());
            }
        }
        return Optional.empty();
    }
}
