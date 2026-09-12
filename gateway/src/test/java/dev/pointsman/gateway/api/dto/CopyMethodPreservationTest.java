package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE CATEGORY, NOT THE INSTANCE.
 *
 * <p>{@code withMessages} exists because {@code service_tier} once silently dropped on redaction:
 * a mutator rebuilt the request through a positional constructor and forgot a component. Adding
 * three components across three copy methods is nine fresh chances to reintroduce exactly that,
 * and a hand-written "assert the copy kept the tier" test would have to be extended by hand every
 * time — which is the same act of remembering that failed the first time.
 *
 * <p>So this test does not name any component. It reflects over the record, finds every
 * {@code withX} copy method, and asserts each one preserves EVERY component except the one its
 * name claims. A component added tomorrow is covered the moment it exists; a {@code withX} added
 * tomorrow is covered the moment it exists.
 *
 * <h2>Why two fixtures rather than one</h2>
 * <p>The replacement value handed to each copy method is read from a SECOND fully-populated
 * instance whose every component differs from the first. That buys two things a single fixture
 * cannot: the "was it replaced?" assertion has a value to expect, and — because the guards below
 * insist the two differ everywhere and are null nowhere — a preservation assertion can never pass
 * vacuously by comparing null to null.
 *
 * <h2>Its sibling</h2>
 * <p>{@code MutatorFieldPreservationTest} closes the same category one layer out: for each
 * registered GUARDRAIL MUTATOR it asserts the complement of that mutator's declared touched-set
 * survives. The two are not redundant and neither subsumes the other. That one covers whoever
 * CALLS a copy method (and reaches {@code withMessages} only incidentally, because a redactor
 * happens to use it); this one covers the copy methods THEMSELVES, including {@code withModel} and
 * {@code withServiceTier}, which no mutator calls and which nothing else would catch.
 *
 * <p>Both fixtures are built through the CANONICAL constructor deliberately. Adding a component to
 * the record breaks their compilation, which forces the next author to populate it here rather
 * than letting a new component slip in silently untested.
 */
class CopyMethodPreservationTest {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** Every component non-null and distinct from {@link #second()}'s. */
    private static ChatCompletionRequest first() {
        ObjectNode choice = NODES.objectNode();
        choice.put("type", "function");
        return new ChatCompletionRequest(
                "gpt-4o",
                List.of(new ChatMessage("user", "first")),
                256,
                0.1d,
                Boolean.FALSE,
                "default",
                List.of(new ToolDefinition("function",
                        new FunctionDefinition("get_weather", "first fixture", NODES.objectNode()))),
                choice,
                Boolean.TRUE,
                // R5 (September 2026 review): the request controls, every one populated and
                // distinct from second()'s, so each copy method is pinned to carry them
                256, NODES.arrayNode().add("END"), 0.9, 42, 0.1, 0.2, java.util.Map.of("1", 1),
                Boolean.TRUE, 3,
                NODES.objectNode().put("type", "json_object"), 1,
                NODES.objectNode().put("voice", "alloy"), NODES.arrayNode().add("text"),
                NODES.objectNode().put("type", "content"), NODES.objectNode().put("search_context_size", "low"));
    }

    /** The same shape with every single component different — the source of replacement values. */
    private static ChatCompletionRequest second() {
        return new ChatCompletionRequest(
                "claude-sonnet-4",
                List.of(new ChatMessage("assistant", "second")),
                512,
                0.9d,
                Boolean.TRUE,
                "flex",
                List.of(new ToolDefinition("function",
                        new FunctionDefinition("send_email", "second fixture", NODES.objectNode()))),
                NODES.textNode("required"),
                Boolean.FALSE,
                512, NODES.textNode("STOP"), 0.5, 7, 0.3, 0.4, java.util.Map.of("2", -1),
                Boolean.FALSE, 1,
                NODES.objectNode().put("type", "text"), 2,
                NODES.objectNode().put("voice", "echo"), NODES.arrayNode().add("audio"),
                NODES.objectNode().put("type", "other"), NODES.objectNode().put("search_context_size", "high"));
    }

    @Test
    @DisplayName("the fixtures are usable: nothing null, nothing equal - or every assertion below is vacuous")
    void fixturesAreFullyPopulatedAndPairwiseDistinct() {
        ChatCompletionRequest a = first();
        ChatCompletionRequest b = second();
        for (RecordComponent component : ChatCompletionRequest.class.getRecordComponents()) {
            Object left = read(component, a);
            Object right = read(component, b);
            assertThat(left).as("fixture 'first' leaves %s null - a new component was added to the "
                    + "record without being populated here, and its preservation is untested",
                    component.getName()).isNotNull();
            assertThat(right).as("fixture 'second' leaves %s null", component.getName()).isNotNull();
            assertThat(left).as("both fixtures give %s the same value, so 'preserved' and "
                    + "'replaced' are indistinguishable for it", component.getName())
                    .isNotEqualTo(right);
        }
    }

    @Test
    @DisplayName("every withX copy method preserves every component except the one it names")
    void everyCopyMethodPreservesEveryOtherComponent() {
        ChatCompletionRequest original = first();
        ChatCompletionRequest replacements = second();
        RecordComponent[] components = ChatCompletionRequest.class.getRecordComponents();
        List<String> exercised = new ArrayList<>();

        for (Method copy : copyMethods()) {
            String named = componentNamedBy(copy);
            assertThat(names(components))
                    .as("%s does not name a record component - either the method is misnamed or "
                            + "the component was renamed out from under it", copy.getName())
                    .contains(named);

            RecordComponent target = componentByName(components, named);
            Object replacement = read(target, replacements);
            assertThat(copy.getParameterTypes()[0])
                    .as("%s takes a %s but names component %s of type %s", copy.getName(),
                            copy.getParameterTypes()[0], named, target.getType())
                    .isAssignableFrom(target.getType());

            ChatCompletionRequest copied = invoke(copy, original, replacement);

            for (RecordComponent component : components) {
                Object actual = read(component, copied);
                if (component.getName().equals(named)) {
                    assertThat(actual).as("%s did not actually replace %s", copy.getName(), named)
                            .isEqualTo(replacement);
                } else {
                    assertThat(actual)
                            .as("%s DROPPED %s - this is the service_tier bug's exact shape: a "
                                    + "positional rebuild that forgot a component", copy.getName(),
                                    component.getName())
                            .isEqualTo(read(component, original));
                }
            }
            exercised.add(copy.getName());
        }

        // A loop that found nothing passes silently, which is the failure mode this whole file is
        // about. Name the three that exist today; a fourth is welcome and needs no edit here.
        assertThat(exercised)
                .as("the copy methods were not discovered - a rename would empty this test rather "
                        + "than fail it")
                .contains("withModel", "withServiceTier", "withMessages");
    }

    /** Public single-argument instance methods named {@code withX} that return the record itself. */
    private static List<Method> copyMethods() {
        List<Method> found = new ArrayList<>();
        for (Method m : ChatCompletionRequest.class.getDeclaredMethods()) {
            if (m.getName().startsWith("with")
                    && m.getParameterCount() == 1
                    && m.getReturnType() == ChatCompletionRequest.class
                    && !m.isSynthetic()) {
                found.add(m);
            }
        }
        return found;
    }

    /** {@code withServiceTier} -> {@code serviceTier}. The convention IS the contract. */
    private static String componentNamedBy(Method copyMethod) {
        String suffix = copyMethod.getName().substring("with".length());
        return suffix.substring(0, 1).toLowerCase(Locale.ROOT) + suffix.substring(1);
    }

    private static List<String> names(RecordComponent[] components) {
        List<String> out = new ArrayList<>();
        for (RecordComponent c : components) {
            out.add(c.getName());
        }
        return out;
    }

    private static RecordComponent componentByName(RecordComponent[] components, String name) {
        for (RecordComponent c : components) {
            if (c.getName().equals(name)) {
                return c;
            }
        }
        throw new AssertionError("no record component named " + name);
    }

    private static Object read(RecordComponent component, Object target) {
        try {
            return component.getAccessor().invoke(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("could not read component " + component.getName(), e);
        }
    }

    private static ChatCompletionRequest invoke(Method copy, ChatCompletionRequest on, Object arg) {
        try {
            return (ChatCompletionRequest) copy.invoke(on, arg);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("could not invoke " + copy.getName(), e);
        }
    }
}
