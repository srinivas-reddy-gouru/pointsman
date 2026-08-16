package dev.pointsman.gateway.guardrail.detect;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The high-confidence secret detectors — true positives by type, and no false positives on prose. */
class SecretPatternsTest {

    @Test
    void detectsKnownCredentialFormats() {
        assertThat(SecretPatterns.detect("sk-proj-ABCDEFGHIJKLMNOPQRSTUVWX")).contains("openai-api-key");
        assertThat(SecretPatterns.detect("sk-ant-api03-ABCDEFGHIJKLMNOPQRSTUV")).contains("anthropic-api-key");
        assertThat(SecretPatterns.detect("AKIAIOSFODNN7EXAMPLE")).contains("aws-access-key-id");
        assertThat(SecretPatterns.detect("token gho_ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")).contains("github-token");
        assertThat(SecretPatterns.detect("-----BEGIN RSA PRIVATE KEY-----")).contains("private-key-block");
        assertThat(SecretPatterns.detect(
                "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"))
                .contains("jwt");
    }

    @Test
    void doesNotFalsePositiveOnOrdinaryText() {
        assertThat(SecretPatterns.detect("What is the capital of France?")).isEmpty();
        assertThat(SecretPatterns.detect("Please summarise this document about sketching.")).isEmpty();
        assertThat(SecretPatterns.detect(null)).isEmpty();
        assertThat(SecretPatterns.detect("")).isEmpty();
    }
}
