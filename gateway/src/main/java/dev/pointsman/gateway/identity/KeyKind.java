package dev.pointsman.gateway.identity;

/**
 * Whose a credential is — distinct from WHERE it acts (its scope chain).
 *
 * <p>{@link #PERSONAL} — created by a person for themselves; carries {@code owner_account_id}
 * and its authority will be bounded by that account's liveness (enforcement is the next slice:
 * the owner becomes a fourth fail-closed parent at resolution). Dies with its owner's access.
 *
 * <p>{@link #SERVICE} — belongs to the scope, not to a person; no owner, survives every
 * departure. What production integrations should use.
 *
 * <p>{@link #UNCLASSIFIED} — the migration's honest stamp on keys issued before the distinction
 * existed: nobody was asked. Enforces exactly as SERVICE, surfaces as its own state so the debt
 * stays visible, and may be settled ONCE, either way. It can never be declared at creation —
 * declaring it would launder "nobody was asked" into an answer.
 */
public enum KeyKind {
    PERSONAL,
    SERVICE,
    UNCLASSIFIED;

    /** The refusal text both doors share when a creation names no kind. */
    public static final String DECLARE_MESSAGE =
            "a key must declare its kind: 'personal' (bounded by the creating account - stops working "
            + "when that account is disabled) or 'service' (belongs to the scope and survives departures)";
}
