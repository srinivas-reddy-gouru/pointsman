package dev.pointsman.gateway.core.grant;

/**
 * The four roles (design.md Part 5.2): verbs, never nouns with a location in them. ADMIN means
 * the same thing wherever it is held; only the scope changes what it reaches.
 *
 * <p>The ordering is the whole point, so it is EXPLICIT: each role carries its strength rather
 * than relying on declaration order by accident. Reordering the declarations changes nothing;
 * changing a strength number is a visible, reviewable act.
 */
public enum Role {

    VIEWER(1),
    DEVELOPER(2),
    ADMIN(3),
    OWNER(4);

    private final int strength;

    Role(int strength) {
        this.strength = strength;
    }

    /** Reads as intent: {@code effective.atLeast(required)} is the whole of rule 6. */
    public boolean atLeast(Role other) {
        return this.strength >= other.strength;
    }

    /** Delegation's rule since review finding 8.20: a grant must sit STRICTLY below the grantor. */
    public boolean strictlyAbove(Role other) {
        return this.strength > other.strength;
    }

    /** The stronger of the two (strongest-grant-wins, design.md Part 5.4). */
    public static Role strongest(Role a, Role b) {
        return a.atLeast(b) ? a : b;
    }
}
