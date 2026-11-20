package dev.pointsman.gateway.routing;

import java.util.Optional;

/**
 * The router's port to ROW-BACKED providers (registry Phase 2): when a route names a provider that
 * has no code bean, the router asks this source before falling back. Implemented by the proxy
 * plane's {@code DynamicProviderFactory}; defined here so routing depends on an abstraction, not on
 * the adapter machinery (no proxy↔routing cycle).
 */
public interface DynamicProviderSource {

    /** The dynamic provider for {@code name}, when the current snapshot declares one. */
    Optional<LlmProvider> forName(String name);
}
