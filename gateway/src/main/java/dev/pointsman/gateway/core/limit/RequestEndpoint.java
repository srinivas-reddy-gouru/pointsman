package dev.pointsman.gateway.core.limit;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The CLOSED value vocabulary of {@link LimitAttribute#ENDPOINT}: the data-plane endpoints this
 * gateway serves, one value per door. A request carries exactly one, declared by the controller
 * that admits it - a REQUIRED argument of the engine's attempt shapes, with no default, for the
 * reason a credential's kind is required at both doors: a default is a value nobody declared,
 * and it would silently label a third endpoint as chat.
 *
 * <p>Closed by the Governs-clause ruling continued: the attribute was kept off the surface while
 * a rule naming it could never match, and an OPEN value set would recreate that defect one value
 * at a time - a rule for {@code /v1/completions} accepted at the door and never firing. So the
 * door refuses a value that is not one of these ({@link #fromWire}); the set grows when an
 * endpoint does. {@code embeddings} is here ahead of its controller because the attribute's
 * point is telling the two apart, and the value must exist before a rule can name it.
 */
public enum RequestEndpoint {
    CHAT_COMPLETIONS("chat.completions"),
    EMBEDDINGS("embeddings");

    private final String wireName;

    RequestEndpoint(String wireName) {
        this.wireName = wireName;
    }

    /** The value a rule's {@code applies_when.endpoint} names and a counter qualifier carries. */
    public String wireName() {
        return wireName;
    }

    /** Every served endpoint's wire name, in declaration order - the menu a refusal quotes. */
    public static List<String> wireNames() {
        return Arrays.stream(values()).map(RequestEndpoint::wireName).toList();
    }

    /** Parse a rule's value, refusing LOUDLY anything the gateway does not serve. */
    public static RequestEndpoint fromWire(String wire) {
        if (wire != null) {
            String wanted = wire.trim().toLowerCase(Locale.ROOT);
            for (RequestEndpoint e : values()) {
                if (e.wireName.equals(wanted)) {
                    return e;
                }
            }
        }
        throw new IllegalArgumentException("'" + wire + "' is not an endpoint this gateway serves; "
                + "applies_when.endpoint accepts " + wireNames()
                + " - a rule naming an unserved endpoint would be stored and never match");
    }
}
