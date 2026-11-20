/**
 * Policies (design.md Part 6): settings that compose down the tree and only ever tighten.
 * Will hold policy definitions (declared in code, each naming its composition operator:
 * MIN_POSITIVE, MAX, INTERSECT, UNION, STRONGEST, OR_TRUE, PLATFORM_ONLY, UNDECIDED), the
 * resolver, and the provenance-carrying Effective result (value, set at, bound by, reason).
 *
 * <p>May not depend on: anything outside {@code dev.pointsman.gateway.core}. Grants give, policies
 * take away; a restriction expressed as a role is in the wrong package by definition.
 */
package dev.pointsman.gateway.core.policy;
