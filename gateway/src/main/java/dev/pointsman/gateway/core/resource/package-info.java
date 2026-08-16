/**
 * Resources (design.md Part 7): objects with identity, versions, and lifecycle that live at
 * a scope and are either PRIVATE or INHERITED - prompts, routing rule sets, evaluation
 * suites, alert destinations, tools, provider credentials (outbound, write-only, never
 * returned by any read). They do not compose; they are visible or they are not.
 *
 * <p>May not depend on: anything outside {@code dev.pointsman.gateway.core}.
 */
package dev.pointsman.gateway.core.resource;
