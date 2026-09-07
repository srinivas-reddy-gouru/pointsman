package dev.pointsman.gateway.registry;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * THE control/data-plane boundary, enforced as a test instead of a convention: the request hot path
 * may depend only on {@link ModelRegistry}/{@link RegistrySnapshot} (pure in-memory reads) — never
 * on the {@code registry.admin} entity/repository layer, which is the control plane's DB access.
 * This is the invariant that keeps the hot path DB-free per request and makes a future physical
 * control-plane extraction a package move, not a rewrite.
 *
 * <p>Allowed to touch {@code registry.admin}: the admin plane itself, {@link ModelRegistry} (the one
 * bridge — its reload() IS the control→data handoff), and {@link RegistryReconciler} (the
 * missed-message backstop poll; scheduled, never on a request thread).
 *
 * <p>Covers REQ-REG-05 (the snapshot is the ONLY read path for the data plane) as a structural
 * (ArchUnit) invariant — the strongest possible form: the wrong dependency won't compile-pass CI,
 * not merely fail at runtime.
 */
class PlaneBoundaryTest {

    private static JavaClasses production;

    @BeforeAll
    static void importProductionClasses() {
        production = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("dev.pointsman.gateway");
    }

    @Test
    void theHotPathNeverTouchesTheControlPlane() {
        noClasses()
                .that().resideOutsideOfPackage("dev.pointsman.gateway.registry.admin..")
                .and().doNotHaveFullyQualifiedName("dev.pointsman.gateway.registry.ModelRegistry")
                .and().doNotHaveFullyQualifiedName("dev.pointsman.gateway.registry.RegistryReconciler")
                .should().dependOnClassesThat().resideInAPackage("dev.pointsman.gateway.registry.admin..")
                .because("the request hot path reads ONLY ModelRegistry.snapshot() — the registry "
                        + "tables belong to the control plane")
                .check(production);
    }

    @Test
    void routingPricingAndTheServePathAreExplicitlyFenced() {
        noClasses()
                .that().resideInAnyPackage(
                        "dev.pointsman.gateway.routing..",
                        "dev.pointsman.gateway.tenancy..",
                        "dev.pointsman.gateway.ratelimit..",
                        "dev.pointsman.gateway.api",
                        "dev.pointsman.gateway.pipeline..",
                        "dev.pointsman.gateway.cache..",
                        "dev.pointsman.gateway.guardrail..",
                        "dev.pointsman.gateway.streaming..")
                .should().dependOnClassesThat().resideInAPackage("dev.pointsman.gateway.registry.admin..")
                .because("routing, pricing/budget, and the serve path are the data plane — they "
                        + "depend on the snapshot, never the registry repository/entities")
                .check(production);
    }
}
