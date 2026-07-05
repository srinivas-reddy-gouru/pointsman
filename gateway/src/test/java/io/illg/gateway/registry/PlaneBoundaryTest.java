package io.illg.gateway.registry;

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
                .importPackages("io.illg.gateway");
    }

    @Test
    void theHotPathNeverTouchesTheControlPlane() {
        noClasses()
                .that().resideOutsideOfPackage("io.illg.gateway.registry.admin..")
                .and().doNotHaveFullyQualifiedName("io.illg.gateway.registry.ModelRegistry")
                .and().doNotHaveFullyQualifiedName("io.illg.gateway.registry.RegistryReconciler")
                .should().dependOnClassesThat().resideInAPackage("io.illg.gateway.registry.admin..")
                .because("the request hot path reads ONLY ModelRegistry.snapshot() — the registry "
                        + "tables belong to the control plane")
                .check(production);
    }

    @Test
    void routingPricingAndTheServePathAreExplicitlyFenced() {
        noClasses()
                .that().resideInAnyPackage(
                        "io.illg.gateway.routing..",
                        "io.illg.gateway.tenancy..",
                        "io.illg.gateway.ratelimit..",
                        "io.illg.gateway.api",
                        "io.illg.gateway.cache..",
                        "io.illg.gateway.guardrail..",
                        "io.illg.gateway.streaming..")
                .should().dependOnClassesThat().resideInAPackage("io.illg.gateway.registry.admin..")
                .because("routing, pricing/budget, and the serve path are the data plane — they "
                        + "depend on the snapshot, never the registry repository/entities")
                .check(production);
    }
}
