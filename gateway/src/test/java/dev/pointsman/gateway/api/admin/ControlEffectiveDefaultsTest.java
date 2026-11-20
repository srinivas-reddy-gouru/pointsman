package dev.pointsman.gateway.api.admin;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * M-DISPLAY-FALLBACK: the admin projection may not declare a default for anything it displays.
 *
 * <p>The defect this makes impossible. {@code ControlEffectiveService} used to read each value as
 * {@code env.getProperty(key, Integer.class, 500)} - a THIRD copy of every default, after the
 * {@code @Value} literal at the consumer and the shipped yaml line. Eight of the twelve copies had
 * drifted. Seven of those eight displayed correctly anyway, purely because a yaml line happened to
 * set the key, which meant deleting a redundant-looking yaml restatement would silently start the
 * page lying. The eighth,
 * {@code pointsman.ratelimit.tpm.default-output-estimate}, had no yaml line at all, so it was
 * simply wrong on screen: 500 displayed, 512 reserved.
 *
 * <p><b>This asserts the mechanism, not the values.</b> A test that compared the displayed numbers
 * against the real defaults would need editing every time a default moved, and would go green again
 * the moment someone updated both copies - which is the state the copies were already in when they
 * drifted. Asserting that no default can be declared here at all is the form that cannot rot: the
 * projection has to read the bean that owns the value, so there is nothing left to disagree with.
 *
 * <p>Scoped to the admin package rather than to one class, so the next projection inherits the
 * rule. {@code @Value} defaults in this package are NOT covered and should not be: a controller
 * configuring its own behaviour is declaring a value, not restating someone else's.
 */
class ControlEffectiveDefaultsTest {

    /** The two overloads that carry no default: the key alone, and the key plus a target type. */
    private static final Set<List<String>> ALLOWED_GET_PROPERTY_SIGNATURES = Set.of(
            List.of("java.lang.String"),
            List.of("java.lang.String", "java.lang.Class"));

    private static JavaClasses adminPlane;

    @BeforeAll
    static void importProductionClasses() {
        adminPlane = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("dev.pointsman.gateway.api.admin");
    }

    @Test
    @DisplayName("M-DISPLAY-FALLBACK: no admin projection declares a default for a value it displays")
    void noDisplayFallbacks() {
        classes()
                .should(neverDeclareAPropertyDefault())
                .because("a value displayed here must be read from the bean the behaviour reads. "
                        + "A default supplied at the display is a third copy of that value, and "
                        + "eight of the twelve that existed had already drifted from the truth")
                .check(adminPlane);
    }

    private static ArchCondition<com.tngtech.archunit.core.domain.JavaClass> neverDeclareAPropertyDefault() {
        return new ArchCondition<>("never declare a property default at the point of display") {
            @Override
            public void check(com.tngtech.archunit.core.domain.JavaClass item, ConditionEvents events) {
                for (JavaMethodCall call : item.getMethodCallsFromSelf()) {
                    String name = call.getTarget().getName();
                    List<String> params = call.getTarget().getRawParameterTypes().stream()
                            .map(com.tngtech.archunit.core.domain.JavaClass::getFullName).toList();
                    boolean offending =
                            ("getProperty".equals(name) && !ALLOWED_GET_PROPERTY_SIGNATURES.contains(params))
                            // "${key:default}" smuggles the same third copy past the overload check
                            || "resolvePlaceholders".equals(name)
                            || "resolveRequiredPlaceholders".equals(name);
                    if (offending) {
                        events.add(SimpleConditionEvent.violated(item,
                                item.getName() + " calls " + name + params + " at "
                                        + call.getSourceCodeLocation()
                                        + " - read the holder bean instead of supplying a default here"));
                    }
                }
            }
        };
    }
}
