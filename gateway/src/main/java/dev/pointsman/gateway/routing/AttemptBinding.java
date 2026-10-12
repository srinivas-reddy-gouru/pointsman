package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.registry.RegistrySnapshot;

/**
 * The configuration ONE physical attempt is bound to (campaign 73, Review 72 F2): the registry snapshot the request was
 * admitted under, which is also the snapshot its routing and quality decision were made on. The router passes it,
 * explicitly, to a {@link BindsGeneration} adapter for every attempt (each retry, each fallback hop, sync and stream),
 * so the adapter serializes the setting the decision validated or refuses the attempt before anything is sent.
 */
public record AttemptBinding(RegistrySnapshot pinned) {

    public AttemptBinding {
        if (pinned == null) {
            throw new IllegalArgumentException("an attempt binding needs the pinned snapshot");
        }
    }

    /** The refusal reason an adapter raises when the live configuration no longer equals the pinned one. */
    public static final String CONFIGURATION_CHANGED = "configuration_changed";

    /** Whether {@code failure}'s chain is a configuration-changed refusal (refused before sending; not a provider fault). */
    public static boolean isConfigurationChanged(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof SingleAttemptDispatch.NotDispatchedException nd && CONFIGURATION_CHANGED.equals(nd.reason())) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
