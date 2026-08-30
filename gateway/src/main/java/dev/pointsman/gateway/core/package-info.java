/**
 * The clean room for the platform tenancy rebuild (docs/project/design/platform/design.md is the authority).
 *
 * <p><b>The boundary rule.</b> This package is self-contained. Nothing in it may depend on
 * {@code dev.pointsman.gateway.identity}, {@code dev.pointsman.gateway.tenancy}, or
 * {@code dev.pointsman.gateway.api.admin} - the model this package replaces. During the migration
 * the dependency arrow points inward only: old code may depend on core, core may never depend
 * on old code. The boundary is enforced by CoreBoundaryTest (ArchUnit), so a violation fails
 * the build at the commit where it happens, not at a review three slices later.
 *
 * <p>Why so strict: new code written next to old code drifts toward the old model's
 * assumptions, and the old model's dead parts survive by being adjacent to something that
 * still works. The wall stands before anything is built inside it.
 *
 * <p>The subpackages map to the design's primitives: scope (the tree), principal (who acts),
 * grant (who may act where), authz (the one decision function), policy (settings that
 * compose), limit (limits and budgets), resource (objects with identity and visibility).
 */
package dev.pointsman.gateway.core;
