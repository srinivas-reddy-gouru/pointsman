package dev.pointsman.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContextManager;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins for the toll fix — the listener that closes unreusable contexts at class end. Named
 * mutations, each proven RED then restored:
 *
 *  - M-NOT-REGISTERED — delete the {@code META-INF/spring.factories} line and the registration
 *    pin reddens. This is the leak-returns hazard: an unregistered listener fails SILENTLY (the
 *    estate stays green, just slow and churning), so registration is asserted directly rather
 *    than inferred from timing.
 *  - M-CLOSE-SHARED — make the predicate return true unconditionally and the plain-class pin
 *    reddens. Closing genuinely shareable contexts would charge every plain
 *    {@code @SpringBootTest} class a fresh boot: correctness of the fix is closing ONLY what
 *    can never be reused.
 */
class UniqueContextCloseListenerTest {

    // ── The registration pin ─────────────────────────────────────────────────────

    @Test
    void listenerIsRegisteredForEverySpringTest() {
        assertThat(new TestContextManager(GatewayApplicationTests.class).getTestExecutionListeners())
                .as("spring.factories must register the close listener globally — silent"
                        + " deregistration brings the zombie-context tolls back with no red test")
                .hasAtLeastOneElementOfType(UniqueContextCloseListener.class);
    }

    // ── The predicate pins: close ONLY what can never be reused ──────────────────

    @Test
    void containerClassesAreUnreusable() {
        assertThat(UniqueContextCloseListener.marksContextUnreusable(ContainerMarked.class)).isTrue();
    }

    @Test
    void dynamicPropertyClassesAreUnreusable_includingViaSuperclass() {
        assertThat(UniqueContextCloseListener.marksContextUnreusable(DynamicPropsMarked.class)).isTrue();
        assertThat(UniqueContextCloseListener.marksContextUnreusable(InheritsDynamicProps.class)).isTrue();
    }

    @Test
    void plainContextsStayCached() {
        // The other half of the rule — a plain @SpringBootTest context IS shareable, and closing
        // it would charge the next class a boot. GatewayApplicationTests is the estate's own
        // plain class, asserted alongside the fixture so the pin holds against the real thing.
        assertThat(UniqueContextCloseListener.marksContextUnreusable(Plain.class)).isFalse();
        assertThat(UniqueContextCloseListener.marksContextUnreusable(GatewayApplicationTests.class)).isFalse();
    }

    @Test
    void nestedClassWithoutOwnMarkerSharesTheOuterContext_soItIsNotClosedEarly() {
        // A @Nested class inside a container class shares the OUTER context; closing it at the
        // nested class's end would rip the context out from under the outer class's remaining
        // tests. The marker search must not traverse enclosing classes.
        assertThat(UniqueContextCloseListener.marksContextUnreusable(ContainerMarked.NestedPlain.class))
                .isFalse();
    }

    // ── Fixtures (never executed as tests — no test methods) ─────────────────────

    @Testcontainers
    static class ContainerMarked {
        class NestedPlain { }
    }

    static class DynamicPropsMarked {
        @DynamicPropertySource
        static void props(DynamicPropertyRegistry registry) { }
    }

    static class InheritsDynamicProps extends DynamicPropsMarked { }

    @SpringBootTest
    static class Plain { }
}
