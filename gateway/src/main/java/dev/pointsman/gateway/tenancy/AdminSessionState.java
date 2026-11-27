package dev.pointsman.gateway.tenancy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * No local revocation cache: every session request checks the shared, committed database.
 * Account versions cover password/enable/role changes, including disable-then-enable. Grant and
 * membership identities cover removal/replacement/expiry, including changes made on another replica.
 * This runs only on the human control plane, never on streaming or accounting requests.
 */
@Service
public class AdminSessionState {
    public static final String ATTRIBUTE = AdminSessionState.class.getName() + ".stamp";
    private final JdbcTemplate jdbc;

    public AdminSessionState(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String current(GatewayUserPrincipal principal) {
        var accounts = jdbc.queryForList("select username,password_hash,role,org_id,enabled,session_version "
                + "from admin_accounts where id = ?", principal.getAccountId());
        if (accounts.size() != 1) return null;
        var a = accounts.getFirst();
        if (!Boolean.TRUE.equals(a.get("enabled"))
                || ((Number) a.get("session_version")).longValue() != principal.getSessionVersion()
                || !Objects.equals(a.get("username"), principal.getUsername())
                || !Objects.equals(a.get("role"), principal.getRole().name())
                || !Objects.equals(a.get("org_id"), principal.getOrgId())
                || !Objects.equals(a.get("password_hash"), principal.getPassword())) return null;
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            // Include row identities: revoke/regrant with the same effective role must not revive cookies.
            var memberships = jdbc.queryForList("select id,workspace_id,workspace_role from workspace_memberships "
                    + "where account_id = ? order by id", principal.getAccountId());
            var grants = jdbc.queryForList("select id,scope_id,role,expires_at from grants "
                    + "where principal_id = ? and revoked_at is null "
                    + "and (expires_at is null or expires_at > CURRENT_TIMESTAMP) order by id", principal.getAccountId());
            for (var rows : java.util.List.of(accounts, memberships, grants)) {
                hash.update((byte) 0);
                for (var row : rows) {
                    for (var value : row.values()) {
                        String text = value instanceof java.sql.Timestamp t ? t.toInstant().toString()
                                : value instanceof OffsetDateTime t ? t.toInstant().toString() : String.valueOf(value);
                        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                        hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                        hash.update(bytes);
                    }
                    hash.update((byte) 1);
                }
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
