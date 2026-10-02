package dev.pointsman.gateway.quality;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * The digests that scope quality evidence. Every component is part of what an observation MEANS: a different
 * organization, profile, profile content, model, model version, registry row or serving pipeline is a different
 * key, so nothing is pooled implicitly and a change behind the same model name starts a new key.
 *
 * <p>Two levels: the SERVING key is fixed when a response is served and travels in the signed receipt; the
 * EVIDENCE key adds what the assessment measured with (rubric, its version, and the evaluator), at ingestion.
 */
public final class EvidenceKeys {

    public static final String SCHEMA = "pointsman.quality-evidence-key/v1";

    private EvidenceKeys() {
    }

    public static String servingKey(UUID orgId, String profileId, String profileDigest, String model,
                                    String modelVersion, String registryDigest, String pipelineDigest) {
        return sha256(SCHEMA, "serving", orgId == null ? "-" : orgId.toString(), nz(profileId), nz(profileDigest),
                nz(model), nz(modelVersion), nz(registryDigest), nz(pipelineDigest));
    }

    public static String evidenceKey(String servingKey, String rubricId, String rubricVersion,
                                     QualitySource.Namespace namespace, String evaluatorIdentity) {
        return sha256(SCHEMA, "evidence", nz(servingKey), nz(rubricId), nz(rubricVersion), namespace.name(),
                nz(evaluatorIdentity));
    }

    public static String sha256(String... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String p : parts) {
                byte[] b = p.getBytes(StandardCharsets.UTF_8);
                // length-prefixed so ("ab","c") and ("a","bc") can never collide
                md.update(Integer.toString(b.length).getBytes(StandardCharsets.UTF_8));
                md.update((byte) ':');
                md.update(b);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String nz(String s) {
        return s == null ? "-" : s;
    }
}
