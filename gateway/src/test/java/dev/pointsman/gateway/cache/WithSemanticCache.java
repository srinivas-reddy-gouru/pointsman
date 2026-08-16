package dev.pointsman.gateway.cache;

import org.springframework.test.context.TestPropertySource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Opts a test class INTO the semantic cache (the test profile defaults it OFF so every test
 * exercises the real request path — routing, admit, provider, reconcile — unless it is
 * deliberately about caching). One line on the class:
 *
 * <pre>{@code @WithSemanticCache}</pre>
 *
 * replaces the stringly {@code @TestPropertySource(properties = "pointsman.cache.enabled=true")}.
 * The dependency-free backends (in-memory vector index, hashing embedder) are already pinned by
 * the profile, so opting in never needs Redis or a model download.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Inherited
@TestPropertySource(properties = "pointsman.cache.enabled=true")
public @interface WithSemanticCache {
}
