package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.KeyKind;
import dev.pointsman.gateway.tenancy.AdminException;

import java.util.Locale;
import java.util.UUID;

/**
 * Body for {@code PUT /admin/keys/{keyId}/kind} (V34) — settling an UNCLASSIFIED key, once.
 * Unlike creation, {@code owner_account_id} IS accepted here: the classifier is naming whose an
 * old key already is (a tightening), not minting authority for themselves — and the service
 * validates the named account exists. Declared kinds are immutable; the service's 409 steers
 * to reissue.
 */
public record ClassifyKeyRequest(
        String kind,
        @JsonProperty("owner_account_id") UUID ownerAccountId
) {
    KeyKind declaredKind() {
        if (kind == null || kind.isBlank()) {
            throw AdminException.badRequest(KeyKind.DECLARE_MESSAGE);
        }
        return switch (kind.trim().toLowerCase(Locale.ROOT)) {
            case "personal" -> KeyKind.PERSONAL;
            case "service" -> KeyKind.SERVICE;
            case "unclassified" -> throw AdminException.badRequest(
                    "unclassified records that nobody was asked - it cannot be declared; " + KeyKind.DECLARE_MESSAGE);
            default -> throw AdminException.badRequest(
                    "unknown kind '" + kind + "' - " + KeyKind.DECLARE_MESSAGE);
        };
    }
}
