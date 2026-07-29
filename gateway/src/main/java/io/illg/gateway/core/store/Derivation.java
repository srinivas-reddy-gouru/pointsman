package io.illg.gateway.core.store;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.UUID;

/**
 * THE one derivation (CORE-3a): the identifiers and slugs V25 computes in SQL, computed
 * identically in Java, so a row created by dual-write today is indistinguishable from one the
 * migration projected, and the shadow's bridge can recompute either. Three consumers - V25's
 * SQL, ShadowAuthz, and CoreProjector - and this class is the single Java source; V25's SQL is
 * the single SQL source; MappingEvidenceTest pins that the two agree for real rows.
 *
 * <p>md5 of a seed string, the 16 digest bytes taken directly as the UUID - identical to
 * Postgres CAST(md5(seed) AS uuid). Deliberately NOT UUID.nameUUIDFromBytes, which sets
 * version bits and would diverge from the SQL.
 */
public final class Derivation {

    private Derivation() {
    }

    /** The platform root's fixed identifier - V25 seeds it on every installation. */
    public static UUID rootScopeId() {
        return md5Uuid("illg:platform-root");
    }

    public static UUID orgScopeId(UUID orgId) {
        return md5Uuid("scope:org:" + orgId);
    }

    public static UUID appScopeId(UUID appId) {
        return md5Uuid("scope:app:" + appId);
    }

    /** One role grant per account - a role change replaces the row at this same id. */
    public static UUID accountRoleGrantId(UUID accountId) {
        return md5Uuid("grant:acct-role:" + accountId);
    }

    public static UUID membershipGrantId(UUID membershipId) {
        return md5Uuid("grant:membership:" + membershipId);
    }

    /** V25's slug rule: lowercased, non-slug runs collapsed to '-', trimmed, id-prefix suffix. */
    public static String slugFor(String name, UUID sourceId) {
        String slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        slug = slug.replaceAll("^-+|-+$", "");
        return slug + "-" + sourceId.toString().substring(0, 8);
    }

    private static UUID md5Uuid(String seed) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5")
                    .digest(seed.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buf = ByteBuffer.wrap(digest);
            return new UUID(buf.getLong(), buf.getLong());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }
}
