/**
 * Limits and budgets (design.md Part 8): the five-dimensional limit rule (metric, window,
 * qualifier, subject, action), rolling and calendar windows, and the admission decision
 * (different keys stack, same key composes tightest-wins, reserve then reconcile).
 *
 * <p>May not depend on: anything outside {@code io.illg.gateway.core}. Counter storage and
 * the shared-counter transport are adapters that depend on this package, never the reverse.
 */
package io.illg.gateway.core.limit;
