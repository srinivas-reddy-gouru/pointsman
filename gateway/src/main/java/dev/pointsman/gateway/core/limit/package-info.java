/**
 * Limits and budgets (design.md Part 8, as since ruled): the limit rule - applies_when
 * (attribute equality, closed vocabulary), count_by (counter partition), amount, budget,
 * rolling and calendar windows, and the action ladder - plus, later, the admission decision
 * (different keys stack, same key composes tightest-wins, reserve then reconcile).
 *
 * <p>May not depend on: anything outside {@code dev.pointsman.gateway.core}. Counter storage and
 * the shared-counter transport are adapters that depend on this package, never the reverse.
 */
package dev.pointsman.gateway.core.limit;
