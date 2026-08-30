package dev.pointsman.gateway.core;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * CORE-0: the clean-room boundary for the platform tenancy rebuild, enforced as a test
 * instead of a convention (the PlaneBoundaryTest idiom, applied to the migration wall).
 * The authority for what is being built inside the wall is docs/project/design/platform/design.md.
 *
 * <p>The arrow points one way, and the asymmetry is deliberate: old packages (identity,
 * tenancy, api.admin) MAY depend on core, because that is how the strangler migration
 * hands traffic over piece by piece. Core may NEVER depend on old packages, because a
 * dependency on the model being replaced is how the old model's assumptions survive the
 * rewrite. There is therefore no rule asserting the permitted direction; a rule cannot
 * assert that something is allowed, only that something is forbidden, so the permitted
 * direction is documented here and the forbidden one is enforced below.
 *
 * <p>The subpackages currently contain only package markers so these rules are live from
 * this commit; the markers are deleted as real classes land.
 */
class CoreBoundaryTest {

    private static JavaClasses production;

    @BeforeAll
    static void importProductionClasses() {
        production = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("dev.pointsman.gateway");
    }

    @Test
    void coreIsSelfContained() {
        noClasses()
                .that().resideInAPackage("dev.pointsman.gateway.core..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.pointsman.gateway.identity..",
                        "dev.pointsman.gateway.tenancy..",
                        "dev.pointsman.gateway.api.admin..")
                .because("the new tenancy model is built in a clean room, and a dependency on "
                        + "the model it replaces is how the old model's assumptions survive the "
                        + "rewrite; old code may depend on core (the strangler handoff), never "
                        + "the reverse")
                .check(production);
    }

    @Test
    void persistenceLivesOnlyInTheStore() {
        noClasses()
                .that().resideInAPackage("dev.pointsman.gateway.core..")
                .and().resideOutsideOfPackage("dev.pointsman.gateway.core.store..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "jakarta.persistence..",
                        "org.springframework.data..")
                .because("the CORE-1b ruling made structural: domain packages hold plain records "
                        + "and pure functions, persistence lives beside them in core.store - so "
                        + "the split cannot erode by someone reasonably deciding one entity would "
                        + "be simpler inline, and the decision keeps its 12,960-cases-in-50ms "
                        + "testability permanently")
                .check(production);
    }

    @Test
    void theCentreIsFrameworkLight() {
        noClasses()
                .that().resideInAnyPackage(
                        "dev.pointsman.gateway.core.scope..",
                        "dev.pointsman.gateway.core.grant..",
                        "dev.pointsman.gateway.core.principal..",
                        "dev.pointsman.gateway.core.authz..",
                        "dev.pointsman.gateway.core.limit..",
                        "dev.pointsman.gateway.core.policy..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework.web..",
                        "org.springframework.http..",
                        "jakarta.persistence..")
                .because("the authorization decision and the tree walk are pure logic; they "
                        + "must be unit-testable without a Spring context, and keeping them free "
                        + "of web and JPA coupling is what lets them be exercised exhaustively "
                        + "rather than through endpoints")
                .check(production);
    }
}
