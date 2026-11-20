package dev.pointsman.gateway.core.store;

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

    /**
     * A credential's place in the scope tree - ALL THREE BRANCHES IN ONE METHOD, deliberately.
     *
     * <p>Two writers must agree about this: V26's SQL backfill and the Java write path. Keeping
     * the branch here rather than at the call sites is what makes that agreement CHECKABLE
     * instead of coincidental - the cross-engine pin compares this method's output against the
     * value the migration actually wrote, which only means something while there is exactly one
     * Java answer to compare.
     *
     * <p><b>{@code userId} is deliberately not consulted, and that is not an oversight.</b> A key
     * attributed to a user still resolves to its application or organisation scope, because a
     * principal is NOT IN THE TREE - membership is many-to-many and containment is not (the
     * ruling recorded in {@code docs/project/design/platform/data-plane-scope.md} section 2). Per-principal
     * policy arrives later as a SUBJECT on a policy value, not as a level of the hierarchy. A
     * later reader who "repairs" this by threading userId through would be rebuilding the exact
     * shape that ruling rejected.
     *
     * <p>A key with neither app nor org points at the platform root: a shorter path composes
     * correctly with no special case, because an absent level already contributes nothing.
     */
    public static UUID credentialScopeId(UUID appId, UUID orgId) {
        if (appId != null) {
            return appScopeId(appId);
        }
        if (orgId != null) {
            return orgScopeId(orgId);
        }
        return rootScopeId();
    }

    /**
     * One limit rule per (level, kind, source row) - V31's seed, computed identically in Java so
     * a rule written by the dual-write hook and one written by the migration for the same column
     * are THE SAME ROW, and a re-written limit updates in place rather than leaving a stale twin.
     * {@code level} is org|app|user|key; {@code kind} is rpm|tpm|budget.
     */
    public static UUID limitRuleId(String level, String kind, UUID rowId) {
        return md5Uuid("limit:" + level + ":" + kind + ":" + rowId);
    }

    /**
     * One projected allow-list per SCOPE (V39's seed, Arc D step 1) - keyed by the SCOPE id,
     * not the source org/app id, so an org row and its scope's row are the same row whichever
     * writer produced it. Computed identically in the migration SQL; the cross-engine pin
     * (AllowPolicyProjectionTest) is what holds the two spellings together - fourth
     * twin-source derivation, same discipline as the previous three.
     */
    public static UUID allowPolicyScopeRowId(UUID scopeId) {
        return md5Uuid("policy:allowed_models:scope:" + scopeId);
    }

    /** One projected allow-list per CREDENTIAL (V39's seed): keyed by the api_keys id. */
    public static UUID allowPolicyCredentialRowId(UUID keyId) {
        return md5Uuid("policy:allowed_models:credential:" + keyId);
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
