package io.illg.gateway.api;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import java.util.List;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

/**
 * CORE-4's real deliverable: the rule that makes finishing the migration inevitable. Every
 * request-handler method in a CONVERTED controller must call the authorization seam
 * (ControlPlaneAuthz.requireAtLeast / requireAtLeastOrNotFound) - so the standing hole where
 * somebody adds an endpoint next month, copies the shape of its neighbours, and quietly
 * skips authorization is CLOSED: under this rule, forgetting fails the build.
 *
 * <p>The scope below names group one's fully-converted controllers. It WIDENS as each
 * conversion group lands (AdminController and ControlController join when groups two and
 * three complete them), and is UNSCOPED - every controller in the codebase - when
 * conversion is done, at which point migration-plan.md's items 1 and 5 are enforced
 * structurally. The companion rule pins the deletion half: a converted controller carries
 * no {@code @PreAuthorize}, class-level or method-level, ever again.
 */
class AuthzSeamRuleTest {

    /** Widened as each conversion group lands; unscoped when no @PreAuthorize remains.
     *  After group three every controller carrying an annotation in the CORE-4 inventory is
     *  here; the closing commit unscopes this list to every controller, and what fails IS the
     *  remaining work - the rule is the inventory. */
    private static final List<String> CONVERTED_CONTROLLERS = List.of(
            "io.illg.gateway.registry.admin.RegistryAdminController",
            "io.illg.gateway.registry.admin.RegistryProviderAdminController",
            "io.illg.gateway.registry.admin.RegistryImportController",
            "io.illg.gateway.api.admin.ObserveMetricsController",
            "io.illg.gateway.api.admin.ObserveAnalyticsController",
            "io.illg.gateway.api.admin.ControlController",
            "io.illg.gateway.api.admin.WorkspaceAdminController",
            "io.illg.gateway.api.admin.AdminController",
            "io.illg.gateway.api.admin.ObserveController",
            "io.illg.gateway.api.admin.HierarchyUserController");

    /** THE RULED SEAM DEFINITION: a call counts as the seam ONLY if it routes through
     *  ShadowAuthz.decide. ControlPlaneAuthz.requireAtLeast* does; WorkspaceScope.require*
     *  does (CORE-3b); UserScope.require* does (group three). Nothing else qualifies -
     *  recognising a guard that bypasses decide would green the build while producing no
     *  shadow evidence, exactly the hole this rule exists to find. */
    private static final String SEAM = "io.illg.gateway.tenancy.ControlPlaneAuthz";
    private static final String WORKSPACE_SEAM = "io.illg.gateway.tenancy.WorkspaceScope";
    private static final String USER_SEAM = "io.illg.gateway.tenancy.UserScope";

    private static JavaClasses production;

    @BeforeAll
    static void importProductionClasses() {
        production = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("io.illg.gateway");
    }

    private static final DescribedPredicate<JavaClass> A_CONVERTED_CONTROLLER =
            new DescribedPredicate<>("a converted controller") {
                @Override
                public boolean test(JavaClass clazz) {
                    return CONVERTED_CONTROLLERS.contains(clazz.getName());
                }
            };

    private static final DescribedPredicate<JavaMethod> A_REQUEST_HANDLER =
            new DescribedPredicate<>("a request handler") {
                @Override
                public boolean test(JavaMethod method) {
                    return Stream.of(GetMapping.class, PostMapping.class, PutMapping.class,
                                    DeleteMapping.class, PatchMapping.class, RequestMapping.class)
                            .anyMatch(method::isAnnotatedWith);
                }
            };

    private static final ArchCondition<JavaMethod> CALL_THE_AUTHORIZATION_SEAM =
            new ArchCondition<>("call the authorization seam (ControlPlaneAuthz.requireAtLeast*)") {
                @Override
                public void check(JavaMethod method, ConditionEvents events) {
                    boolean calls = method.getCallsFromSelf().stream().anyMatch(call ->
                            (SEAM.equals(call.getTargetOwner().getName())
                                    && call.getTarget().getName().startsWith("requireAtLeast"))
                                    || (WORKSPACE_SEAM.equals(call.getTargetOwner().getName())
                                    && call.getTarget().getName().startsWith("require"))
                                    || (USER_SEAM.equals(call.getTargetOwner().getName())
                                    && call.getTarget().getName().startsWith("require")));
                    if (!calls) {
                        events.add(SimpleConditionEvent.violated(method,
                                method.getFullName() + " performs no authorization call - "
                                        + "an endpoint nobody authorizes is an endpoint anybody can call"));
                    }
                }
            };

    @Test
    void everyHandlerInAConvertedControllerCallsTheSeam() {
        methods()
                .that().areDeclaredInClassesThat(A_CONVERTED_CONTROLLER)
                .and(A_REQUEST_HANDLER)
                .should(CALL_THE_AUTHORIZATION_SEAM)
                .because("a converted controller has no @PreAuthorize to fall back on, so a "
                        + "handler that skips the seam is unprotected; this rule converts that "
                        + "mistake from a review catch into a build failure")
                .check(production);
    }

    @Test
    void aConvertedControllerNeverCarriesPreAuthorizeAgain() {
        noClasses().that(A_CONVERTED_CONTROLLER)
                .should().beAnnotatedWith(PreAuthorize.class)
                .because("the deletion rule: the old mechanism is removed in the same commit "
                        + "that replaces it, and never comes back")
                .check(production);
        noMethods().that().areDeclaredInClassesThat(A_CONVERTED_CONTROLLER)
                .should().beAnnotatedWith(PreAuthorize.class)
                .because("same rule, method level")
                .check(production);
    }
}
