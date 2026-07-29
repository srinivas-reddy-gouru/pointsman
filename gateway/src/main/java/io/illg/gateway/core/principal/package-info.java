/**
 * Principals (design.md Part 2): anything that can be granted a role or held responsible for
 * an action - humans and service principals, first class. Will hold the principal model and
 * its lifecycle (invitation, suspension, deletion, the last-owner rule).
 *
 * <p>May not depend on: anything outside {@code io.illg.gateway.core}, and no Spring web or
 * JPA annotations (CoreBoundaryTest rule 3). In particular this package never depends on the
 * old {@code identity} package it replaces.
 */
package io.illg.gateway.core.principal;
