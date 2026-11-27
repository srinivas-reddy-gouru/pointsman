package dev.pointsman.gateway.tenancy;

import java.nio.charset.StandardCharsets;

/** One policy for new accounts, bootstrap and password changes; bcrypt's limit is bytes. */
public final class AdminPasswordPolicy {
    private AdminPasswordPolicy() { }

    public static void requireValid(String password) {
        if (password == null || password.isBlank() || password.codePointCount(0, password.length()) < 12
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw AdminException.badRequest("Password must have at least 12 characters and at most 72 UTF-8 bytes");
        }
    }
}
