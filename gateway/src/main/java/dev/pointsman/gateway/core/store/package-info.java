/**
 * Persistence for the tenancy core (CORE-1b), and the ONLY place inside
 * {@code dev.pointsman.gateway.core} where JPA or Spring Data may appear - enforced by
 * CoreBoundaryTest. The domain packages (scope, principal, grant, authz) stay framework-free
 * plain records and pure functions; this package holds the entities, the repositories, and
 * the EXPLICIT mapping between the two. No shared base types, no mapping magic: an entity
 * and its record are separate on purpose, so the decision function keeps its
 * 12,960-cases-in-50ms testability forever.
 *
 * <p>Path maintenance lives in exactly one place: {@code CoreStore.createScope} computes the
 * materialized path (id-based, root-first, including self) from the parent's path. No other
 * writer exists, so no caller can create a scope with an inconsistent path. Re-parenting is
 * deliberately UNIMPLEMENTED in this slice - it is a rare, audited operation that rewrites
 * descendant paths in one transaction and deserves its own slice.
 *
 * <p>Two schema constraints are PostgreSQL partial unique indexes (single platform root; one
 * alive grant per principal per scope) that the H2 fast suite never sees, so both are ALSO
 * enforced here in application code. The index is the backstop, never the only wall.
 */
package dev.pointsman.gateway.core.store;
