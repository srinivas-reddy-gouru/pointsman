package dev.pointsman.gateway.exception.strategy;

/**
 * Fallback strategy used when no provider-specific strategy is registered.
 *
 * <p>This class is intentionally <em>not</em> a Spring {@code @Component}.
 * It is instantiated directly by {@link dev.pointsman.gateway.exception.ProviderExceptionMapper}
 * as a final catch-all, so it never competes with provider-specific strategies
 * in the Spring-managed {@code List<ProviderExceptionStrategy>}.
 *
 * <p>All logic is inherited from {@link AbstractProviderExceptionStrategy}.
 * No provider-specific overrides are needed — the abstract base's generic pipeline
 * (HTTP status, keywords, cause-chain traversal) handles any unknown provider.
 *
 * <h2>When is this used?</h2>
 * <ul>
 *   <li>A new provider is added without a matching strategy yet.</li>
 *   <li>A provider name arrives that doesn't match any registered strategy.</li>
 * </ul>
 */
public final class GenericExceptionStrategy extends AbstractProviderExceptionStrategy {

    /** Matches any provider name — used as a last resort by the mapper. */
    @Override
    public boolean supports(String provider) {
        return true;
    }
}
