package dev.pointsman.gateway.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Response-reuse trust identity, independent of generation settings and quality qualification. Every deployment's
 * provider, canonical model and effective accepted-id set participate, including possible fallback destinations.
 * It is pinned with the immutable registry snapshot. A policy edit partitions exact/semantic cache and shared work;
 * existing requests may finish under their original policy. Set order, duplicates and redundant canonical ids do not
 * change the digest. Memoization uses snapshot identity, never the mutable live registry.
 */
public final class RegistryTrustDigest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private record Memo(RegistrySnapshot snapshot, String digest) {
    }

    private static volatile Memo last = new Memo(null, null);

    private RegistryTrustDigest() {
    }

    public static String of(RegistrySnapshot snapshot) {
        if (snapshot == null) {
            return "no-registry";
        }
        Memo m = last;
        if (m.snapshot() == snapshot) {
            return m.digest();
        }
        String d = compute(snapshot);
        last = new Memo(snapshot, d);
        return d;
    }

    static String compute(RegistrySnapshot snapshot) {
        List<List<String>> declared = new ArrayList<>();
        for (RegistrySnapshot.ModelEntry e : snapshot.models().values()) {
            List<String> row = new ArrayList<>();
            row.add(String.valueOf(e.provider()));
            row.add(String.valueOf(e.modelId()));
            row.addAll(new java.util.TreeSet<>(e.acceptedResponseIds()));
            declared.add(row);
        }
        declared.sort((left, right) -> {
            for (int i = 0; i < Math.min(left.size(), right.size()); i++) {
                int compared = left.get(i).compareTo(right.get(i));
                if (compared != 0) return compared;
            }
            return Integer.compare(left.size(), right.size());
        });
        try {
            byte[] canonical = JSON.writeValueAsString(declared).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("response trust digest", e);
        }
    }
}
