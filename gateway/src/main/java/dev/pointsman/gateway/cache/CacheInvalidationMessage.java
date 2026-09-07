package dev.pointsman.gateway.cache;

import java.util.regex.Pattern;

/**
 * The wire vocabulary of {@code illg:cache:invalidate} (multi-instance slice B, finding M-3): what one
 * instance publishes when its admin door flushes the cache, and what every other instance's
 * {@link CacheInvalidationListener} reads before dropping its own L1.
 *
 * <p>Two legitimate messages and nothing else: {@code all} (the tenant-less flush) and
 * {@code tenant:<id>} (one tenant). The prefix keeps the all-marker and a tenant id distinguishable
 * on the wire by construction - an all-flush is never spelled as a wildcard, so a wildcard can never
 * be mistaken for one. The tenant half carries the SAME refusal the door applies (review finding 8.19,
 * {@link #GLOB_METACHARACTER}): a message whose tenant holds a key-pattern metacharacter is
 * {@link Kind#REFUSED}, dropped and counted, never applied. The door refuses before publishing, so a
 * refused message on the wire is a foreign publisher, not a gateway; the listener refuses it anyway
 * because a wire is not a trust boundary the door's check can be assumed to have crossed.
 */
public record CacheInvalidationMessage(Kind kind, String tenant, String reason) {

    /** The Redis key-pattern metacharacters, ONE definition for the door and the wire (8.19). */
    public static final Pattern GLOB_METACHARACTER = Pattern.compile("[*?\\[\\]\\\\]");

    public static final String ALL = "all";
    public static final String TENANT_PREFIX = "tenant:";

    public enum Kind { ALL, TENANT, REFUSED }

    public static CacheInvalidationMessage all() {
        return new CacheInvalidationMessage(Kind.ALL, null, null);
    }

    /** A tenant message; the caller has already refused globs, and this refuses them again. */
    public static CacheInvalidationMessage tenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return refused("tenant is blank");
        }
        String id = tenantId.trim();
        if (GLOB_METACHARACTER.matcher(id).find()) {
            return refused("tenant carries a glob metacharacter: " + id);
        }
        return new CacheInvalidationMessage(Kind.TENANT, id, null);
    }

    private static CacheInvalidationMessage refused(String reason) {
        return new CacheInvalidationMessage(Kind.REFUSED, null, reason);
    }

    /** The message as published. Only {@link Kind#ALL} and {@link Kind#TENANT} have a wire form. */
    public String wire() {
        return switch (kind) {
            case ALL -> ALL;
            case TENANT -> TENANT_PREFIX + tenant;
            case REFUSED -> throw new IllegalStateException("a refused message has no wire form: " + reason);
        };
    }

    /** Parse what arrived; anything outside the two legitimate forms is {@link Kind#REFUSED}. */
    public static CacheInvalidationMessage parse(String raw) {
        if (raw == null) {
            return refused("null message");
        }
        String s = raw.trim();
        if (ALL.equals(s)) {
            return all();
        }
        if (s.startsWith(TENANT_PREFIX)) {
            return tenant(s.substring(TENANT_PREFIX.length()));
        }
        return refused("unknown message form: " + (s.length() > 80 ? s.substring(0, 80) + "..." : s));
    }

    public boolean refused() {
        return kind == Kind.REFUSED;
    }
}
