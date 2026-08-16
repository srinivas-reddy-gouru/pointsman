/**
 * The authorization decision (design.md Part 5.3): one function, allow(principal, action,
 * target scope), called by every endpoint, containing no endpoint-specific role lists.
 * Will hold the path walk, strongest-grant-wins, the tenant-wall check, and the refusal
 * semantics (unreadable reads are not-found, forbidden writes are forbidden).
 *
 * <p>May not depend on: anything outside {@code dev.pointsman.gateway.core}, and no Spring web or
 * JPA annotations (CoreBoundaryTest rule 3). The decision is pure logic over inputs handed
 * to it - that is what lets it be exercised exhaustively in unit tests rather than through
 * endpoints.
 */
package dev.pointsman.gateway.core.authz;
