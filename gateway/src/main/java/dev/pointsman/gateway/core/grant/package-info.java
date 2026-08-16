/**
 * Grants (design.md Part 5): the single authorization record - one principal holds one role
 * at one scope. Will hold the grant model, the four roles (OWNER, ADMIN, DEVELOPER, VIEWER,
 * verbs never nouns with a location in them), and the delegation rule (nobody grants what
 * they do not hold, at a scope not on their path).
 *
 * <p>May not depend on: anything outside {@code dev.pointsman.gateway.core}, and no Spring web or
 * JPA annotations (CoreBoundaryTest rule 3). Grants only ever add; restriction is policy's
 * job, and that separation is load-bearing.
 */
package dev.pointsman.gateway.core.grant;
