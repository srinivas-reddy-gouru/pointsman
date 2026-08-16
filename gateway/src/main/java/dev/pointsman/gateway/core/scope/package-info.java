/**
 * The scope tree (design.md Part 1): one self-referencing entity for every node - platform
 * root, tenants, groups. Will hold the scope model, the materialized ancestor path, the
 * tenant-wall predicate (nothing crosses a tenant boundary), and the lifecycle states
 * (ACTIVE, SUSPENDED, DELETING).
 *
 * <p>May not depend on: anything outside {@code dev.pointsman.gateway.core}, and no Spring web or
 * JPA annotations - the tree walk is pure logic, unit-testable without a Spring context
 * (CoreBoundaryTest rule 3). Persistence adapters live elsewhere and depend on this package,
 * never the reverse.
 */
package dev.pointsman.gateway.core.scope;
