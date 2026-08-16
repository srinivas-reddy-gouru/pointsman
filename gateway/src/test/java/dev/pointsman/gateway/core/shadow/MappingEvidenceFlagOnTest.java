package dev.pointsman.gateway.core.shadow;

import org.springframework.test.context.TestPropertySource;

/**
 * CORE-3b's ACCEPTANCE TEST: every CORE-2c mapping-evidence flow, re-run with the core
 * DECIDING ({@code pointsman.authz.core.decides=true}). The inherited tests assert per-flow
 * comparison advance and zero disagreements over real Postgres and real HTTP - flag-on, an
 * advancing agree counter means the flipped decider produced the SAME answers the old checks
 * would have, on the exact upgrade-path data shape. The container is shared with the parent
 * class; every test rebuilds both worlds from scratch, so the two contexts cannot see each
 * other's rows.
 */
@TestPropertySource(properties = "pointsman.authz.core.decides=true")
class MappingEvidenceFlagOnTest extends MappingEvidenceTest {
}
