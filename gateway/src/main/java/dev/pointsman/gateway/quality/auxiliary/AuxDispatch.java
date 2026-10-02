package dev.pointsman.gateway.quality.auxiliary;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.routing.LlmProvider;
import dev.pointsman.gateway.routing.SingleAttemptDispatch;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;

/**
 * How an auxiliary attempt reaches its provider (review 10, C4). Production wires {@link SingleAttemptDispatch} - one
 * governed send with breaker admission, pool-selected credential and outbound accounting. The default REFUSES, so a
 * caller that was never wired cannot quietly fall back to an ungoverned {@code provider.complete}.
 */
@FunctionalInterface
public interface AuxDispatch {

    ChatCompletionResponse complete(LlmProvider provider, RouteCandidate candidate, ChatCompletionRequest request);

    AuxDispatch UNWIRED = (p, c, r) -> {
        throw new SingleAttemptDispatch.NotDispatchedException("no_dispatch_governance");
    };

    static AuxDispatch of(SingleAttemptDispatch dispatch) {
        return dispatch::complete;
    }
}
