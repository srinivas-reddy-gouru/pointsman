/**
 * The shadow comparator (CORE-2b, design.md Part 14.12): on every hooked control-plane
 * authorization check, the new model computes an answer alongside the old one. THE OLD CHECK
 * STILL DECIDES. The new answer is compared, counted, and - for disagreements only - recorded
 * with enough context to act on. Nothing else.
 *
 * <p>Three outcomes, not two: AGREE, DISAGREE, and NOT_COMPARABLE (the new model has no data
 * for this principal or scope - most of the test estate creates accounts at runtime that the
 * V25 projection never saw, so this outcome DOMINATES by design and keeps the disagreement
 * signal readable). The promotion criterion is two numbers: zero disagreements, and comparable
 * coverage high enough that the zero means something.
 *
 * <p>The absolute property: the shadow can never affect a request. Its internals swallow every
 * exception, AND every call site wraps it again - a comparator that throws on every invocation
 * must leave every existing authorization test passing. That double wall is the licence for
 * putting unproven code on the request path.
 *
 * <p>This package bridges the two worlds by VALUE, never by import: old-world identifiers
 * arrive as UUIDs and the projection's derivation (V25's md5 scheme) is recomputed here, so
 * core still imports nothing from identity, tenancy, or api.admin.
 */
package dev.pointsman.gateway.core.shadow;
