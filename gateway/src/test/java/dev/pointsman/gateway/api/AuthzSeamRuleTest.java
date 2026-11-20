package dev.pointsman.gateway.api;

import com.tngtech.archunit.base.DescribedPredicate;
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
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-4's real deliverable, now UNSCOPED: every request-handler method in EVERY controller
 * must call the authorization seam, or carry an individually reasoned exclusion below. The
 * standing hole this closes: somebody adds an endpoint next month, copies the shape of its
 * neighbours, and quietly skips authorization - under this rule, forgetting fails the build.
 * With this rule unscoped and zero {@code @PreAuthorize} remaining, items 1 and 5 of
 * docs/project/plans/migration-plan.md's definition of done are enforced by the build.
 *
 * <p>THE RULED SEAM DEFINITION: a call counts as the seam ONLY if it routes through
 * ShadowAuthz.decide. ControlPlaneAuthz.requireAtLeast* does; WorkspaceScope.require* does
 * (CORE-3b); UserScope.require* does (CORE-4 group three). Nothing else qualifies -
 * recognising a guard that bypasses decide would green the build while producing no shadow
 * evidence, exactly the hole this rule exists to find.
 *
 * <p>FOURTH CLAUSE (Arc A): a handler that authorizes NATIVELY through CORE's own decider
 * also counts - a call, direct or through same-class private helpers, that reaches
 * {@code core.authz.Authz.allow} or {@code Authz.mayGrant}. The shadow-evidence reasoning
 * above does not apply to these surfaces: the scope-tree endpoints are the first with no
 * old-world twin, so there is nothing for ShadowAuthz to compare against and never will be.
 * The recognition is deliberately narrow - only the two DECIDING methods qualify (a call
 * that merely reads {@code effectiveRole} for display authorizes nothing), and the helper closure stays within its class except the explicitly audited ScopeAdminController.requireAtScope door, whose implementation is traversed to the native decider. A helper name alone never authorizes.
 *
 * <p>THE EXCLUSION LIST IS DELIBERATELY HEAVY: one entry per handler, each with its reason -
 * never a wildcard, never a package pattern. A wildcard would silently cover whatever gets
 * added to that package later; a named list forces the next person to write a reason down,
 * which means somebody can disagree with it. Every entry here is an endpoint nobody is
 * checking, and the companion test refuses stale entries so the list can only shrink
 * honestly.
 */
class AuthzSeamRuleTest {

    private static final String SEAM = "dev.pointsman.gateway.tenancy.ControlPlaneAuthz";
    private static final String WORKSPACE_SEAM = "dev.pointsman.gateway.tenancy.WorkspaceScope";
    private static final String USER_SEAM = "dev.pointsman.gateway.tenancy.UserScope";

    /** Key: SimpleClassName.methodName. Value: WHY this handler carries no authorization call. */
    private static final Map<String, String> EXCLUDED_HANDLERS = Map.ofEntries(
            Map.entry("ChatCompletionsController.chatCompletions",
                    "the /v1 data plane: API-key trust domain (ApiKeyAuthFilter), and data-plane "
                            + "credential scoping is a separate later arc by the migration charter"),
            Map.entry("ModelsController.listModels",
                    "the /v1 data plane: the model catalog for API-key callers, same trust domain "
                            + "and same charter exclusion as chat completions"),
            Map.entry("ModelsController.catalogPage", "bounded /v1 model catalog; API-key caller allow-set and same data-plane trust domain as listModels; caller/auth parity covered by ModelsControllerTest"),
            Map.entry("ModelsController.catalogEntry", "exact /v1 catalog entry; API-key allow-set concealment and same charter scope as getModel; covered by ModelsControllerTest"),
            Map.entry("ModelsController.getModel",
                    "the /v1 data plane: single-model lookup, same reasoning as listModels"),
            Map.entry("FeedbackController.feedback",
                    "the /v1 data plane: reward ingestion correlated by decision_id, API-key trust "
                            + "domain, charter-excluded with the rest of /v1"),
            Map.entry("QualityAssessmentController.submit",
                    "the /v1 data plane: quality evidence correlated by a signed quality receipt, API-key trust "
                            + "domain like /v1/feedback; the trusted-source check is in QualityEvidenceService "
                            + "(registered validator per organization and rubric)"),
            Map.entry("DiagnosticsController.threadInfo",
                    "/internal: gated at the FILTER CHAIN (SecurityConfig: /internal/** requires "
                            + "role ADMIN) - chain-level, deliberately outside the seam until the "
                            + "data-plane arc decides /internal's future"),
            Map.entry("CacheAdminController.invalidate",
                    "/internal: same filter-chain ADMIN gate as DiagnosticsController"),
            Map.entry("AdminAuthController.login",
                    "authentication itself: reachable anonymously by design (permitAll) - it is "
                            + "how a caller becomes authorized, so it cannot require authorization"),
            Map.entry("AdminAuthController.me",
                    "identity echo of the caller's OWN session - there is no target to authorize "
                            + "against, and it must work for every authenticated role"),
            Map.entry("AdminAuthController.logout",
                    "terminates the caller's OWN session only - same no-target reasoning as me()"));

    private static JavaClasses production;

    @BeforeAll
    static void importProductionClasses() {
        production = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("dev.pointsman.gateway");
    }

    private static final DescribedPredicate<JavaMethod> A_REQUEST_HANDLER =
            new DescribedPredicate<>("a request handler") {
                @Override
                public boolean test(JavaMethod method) {
                    return Stream.of(GetMapping.class, PostMapping.class, PutMapping.class,
                                    DeleteMapping.class, PatchMapping.class, RequestMapping.class)
                            .anyMatch(method::isAnnotatedWith);
                }
            };

    private static String key(JavaMethod method) {
        return method.getOwner().getSimpleName() + "." + method.getName();
    }

    private static final String CORE_AUTHZ = "dev.pointsman.gateway.core.authz.Authz";
    private static final Set<String> CORE_DECIDERS = Set.of("allow", "mayGrant", "mayRevoke");

    private static boolean callsTheSeam(JavaMethod method) {
        var seen = new java.util.HashSet<String>();
        var work = new java.util.ArrayDeque<JavaMethod>();
        work.add(method);
        while (!work.isEmpty()) {
            var current = work.poll();
            if (!seen.add(current.getFullName())) continue;
            for (var call : current.getCallsFromSelf()) {
                String owner=call.getTargetOwner().getName(), name=call.getTarget().getName();
                if ((SEAM.equals(owner) && name.startsWith("requireAtLeast"))
                        || (WORKSPACE_SEAM.equals(owner) && name.startsWith("require"))
                        || (USER_SEAM.equals(owner) && name.startsWith("require"))
                        || (CORE_AUTHZ.equals(owner) && CORE_DECIDERS.contains(name))) return true;
                // Same-class helper closure, as for the native core clause. A helper alone never qualifies.
                if (current.getOwner().getName().equals(owner)) current.getOwner().getMethods().stream()
                        .filter(m->m.getName().equals(name)).forEach(work::add);
                // The one explicitly audited delegated scope door used by bounded scope reads.
                // Follow its implementation to Authz.allow; its name alone is insufficient.
                if (owner.equals("dev.pointsman.gateway.api.admin.ScopeAdminController") && name.equals("requireAtScope"))
                    call.getTargetOwner().getMethods().stream().filter(m->m.getName().equals(name)).forEach(work::add);
            }
        }
        return false;
    }

    private static final ArchCondition<JavaMethod> CALL_THE_SEAM_OR_BE_EXCLUDED =
            new ArchCondition<>("call the authorization seam, or carry a reasoned exclusion") {
                @Override
                public void check(JavaMethod method, ConditionEvents events) {
                    if (EXCLUDED_HANDLERS.containsKey(key(method))) {
                        return;
                    }
                    if (!callsTheSeam(method)) {
                        events.add(SimpleConditionEvent.violated(method,
                                method.getFullName() + " performs no authorization call and has "
                                        + "no exclusion entry - an endpoint nobody authorizes is "
                                        + "an endpoint anybody can call"));
                    }
                }
            };

    @Test
    void everyHandlerEverywhereCallsTheSeamOrIsExcludedWithAReason() {
        com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods()
                .that().areDeclaredInClassesThat().areAnnotatedWith(RestController.class)
                .and(A_REQUEST_HANDLER)
                .should(CALL_THE_SEAM_OR_BE_EXCLUDED)
                .because("the migration's definition of done, item 5: every controller method "
                        + "performs an authorization call, enforced by a rule rather than review")
                .check(production);
    }

    /** The exclusion list can only shrink honestly: an entry whose handler no longer exists,
     *  or now calls the seam, is STALE and fails here - exemptions never outlive their reason. */
    @Test
    void everyExclusionEntryIsAliveAndStillNeeded() {
        List<JavaMethod> handlers = production.stream()
                .filter(c -> c.isAnnotatedWith(RestController.class))
                .flatMap(c -> c.getMethods().stream())
                .filter(A_REQUEST_HANDLER::test)
                .toList();
        Set<String> handlerKeys = handlers.stream().map(AuthzSeamRuleTest::key)
                .collect(Collectors.toSet());
        for (String excluded : EXCLUDED_HANDLERS.keySet()) {
            assertThat(handlerKeys)
                    .as("exclusion entry '%s' names a handler that no longer exists", excluded)
                    .contains(excluded);
        }
        for (JavaMethod handler : handlers) {
            if (EXCLUDED_HANDLERS.containsKey(key(handler)) && callsTheSeam(handler)) {
                throw new AssertionError("exclusion entry '" + key(handler)
                        + "' is stale: the handler now calls the seam - delete the entry");
            }
        }
    }

    @Test
    void noControllerAnywhereCarriesPreAuthorize() {
        com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses()
                .that().areAnnotatedWith(RestController.class)
                .should().beAnnotatedWith(PreAuthorize.class)
                .because("definition of done, item 1: no @PreAuthorize anywhere - the deletion "
                        + "rule made each replacement remove the old mechanism in the same commit")
                .check(production);
        com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods()
                .that().areDeclaredInClassesThat().areAnnotatedWith(RestController.class)
                .should().beAnnotatedWith(PreAuthorize.class)
                .because("same rule, method level")
                .check(production);
    }
}
