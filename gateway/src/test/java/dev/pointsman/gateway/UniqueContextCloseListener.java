package dev.pointsman.gateway;

import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.Method;

/**
 * Closes a test class's application context at the end of the class WHEN that context can never
 * be reused — registered for every Spring test via {@code META-INF/spring.factories}.
 *
 * <p>A class that declares its own {@link DynamicPropertySource} (container ports, per-class stub
 * URLs) or carries {@link Testcontainers} produces a context whose cache key no other class can
 * ever hit. Left in Spring's 32-slot context cache, such contexts are pure liability: their
 * connection pools and schedulers churn against backends that died with the class, and when the
 * cache overflows, the eviction close runs on the main thread INSIDE whichever innocent class
 * triggered it — grinding through dead-socket timeouts that the measurement clocked at ~30s per
 * eviction. Closing here instead is fast (measured: milliseconds) because the class's own
 * backend is still alive: Testcontainers stops containers via the JUnit extension Store
 * ({@code TestcontainersExtension$StoreAdapter implements CloseableResource}), and the store
 * unwinds only AFTER every afterAll callback, including Spring's — so this listener always runs
 * before the container dies, regardless of annotation order on the class.
 *
 * <p>Contexts WITHOUT these markers are genuinely shareable and stay cached — this must never
 * close them, or every plain {@code @SpringBootTest} class would pay a fresh boot.
 */
public class UniqueContextCloseListener extends AbstractTestExecutionListener {

    /** After the standard listeners (DirtiesContext runs at 3000) — this is a cleanup of last resort. */
    @Override
    public int getOrder() {
        return 4000;
    }

    @Override
    public void afterTestClass(TestContext testContext) {
        Class<?> testClass = testContext.getTestClass();
        if (marksContextUnreusable(testClass)) {
            testContext.markApplicationContextDirty(DirtiesContext.HierarchyMode.EXHAUSTIVE);
        }
    }

    /**
     * Marker search covers the class and its superclasses, deliberately NOT enclosing classes:
     * a {@code @Nested} class without its own marker shares the outer context, and the outer
     * class's own afterTestClass is the right moment to close that.
     */
    static boolean marksContextUnreusable(Class<?> testClass) {   // package-private for the predicate pins
        if (AnnotatedElementUtils.hasAnnotation(testClass, Testcontainers.class)) {
            return true;
        }
        for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.isAnnotationPresent(DynamicPropertySource.class)) {
                    return true;
                }
            }
        }
        return false;
    }
}
