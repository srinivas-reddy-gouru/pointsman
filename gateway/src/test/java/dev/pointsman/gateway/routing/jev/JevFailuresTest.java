package dev.pointsman.gateway.routing.jev;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The failure vocabulary is closed and the asynchronous envelopes are unwrapped. The pin that
 * matters: the HTTP client's own deadline arrives WRAPPED, and it used to be reported as a generic
 * invalid response - so the timeout label was reachable only from a mocked transport.
 */
class JevFailuresTest {

    @Test void wrappedClientTimeoutsAreTimeoutsNotGenericFailures() {
        assertThat(JevFailures.classify(new ExecutionException(new HttpTimeoutException("request timed out"))))
                .isEqualTo(JevReason.TIMEOUT);
        assertThat(JevFailures.classify(new TimeoutException())).isEqualTo(JevReason.TIMEOUT);
        assertThat(JevFailures.classify(new CompletionException(new HttpTimeoutException("x")))).isEqualTo(JevReason.TIMEOUT);
    }

    @Test void connectionFailuresAreDistinctFromDeadlines() {
        assertThat(JevFailures.classify(new ExecutionException(new HttpConnectTimeoutException("connect timed out"))))
                .isEqualTo(JevReason.CONNECT_FAILED);
        assertThat(JevFailures.classify(new ExecutionException(new ConnectException("refused"))))
                .isEqualTo(JevReason.CONNECT_FAILED);
    }

    @Test void interruptionAndTypedReasonsSurviveUnwrapping() {
        assertThat(JevFailures.classify(new InterruptedException())).isEqualTo(JevReason.INTERRUPTED);
        assertThat(JevFailures.classify(new ExecutionException(new JevTransportException(JevReason.RESPONSE_LIMIT))))
                .isEqualTo(JevReason.RESPONSE_LIMIT);
        assertThat(JevFailures.classify(new ExecutionException(new ExecutionException(new IOException("reset")))))
                .isEqualTo(JevReason.TRANSPORT_FAILED);
        assertThat(JevFailures.classify(new IllegalStateException("anything else"))).isEqualTo(JevReason.TRANSPORT_FAILED);
    }

    @Test void everyFailureReasonIsInTheFailedCategoryAndOnlyFailedReasonsCanBeTransportExceptions() {
        for (JevReason r : JevReason.values()) {
            if (r.category() == JevReason.Category.FAILED) {
                assertThat(new JevTransportException(r).reason()).isEqualTo(r);
            }
        }
        assertThatThrownBy(() -> new JevTransportException(JevReason.LOW_CONFIDENCE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new JevTransportException(JevReason.TIMEOUT).getCause()).isNull();
        assertThat(new JevTransportException(JevReason.TIMEOUT).getStackTrace()).isEmpty();
    }

    @Test void labelsRoundTripAndUpstreamStatusesMapDeliberately() {
        for (JevReason r : JevReason.values()) assertThat(JevReason.fromLabel(r.label())).isSameAs(r);
        assertThat(JevReason.fromLabel("not-a-reason")).isNull();
        assertThat(JevReason.forUpstreamStatus(429)).isEqualTo(JevReason.UPSTREAM_RATE_LIMIT);
        assertThat(JevReason.forUpstreamStatus(529)).isEqualTo(JevReason.UPSTREAM_OVERLOADED);
        assertThat(JevReason.forUpstreamStatus(503)).isEqualTo(JevReason.UPSTREAM_OVERLOADED);
        assertThat(JevReason.forUpstreamStatus(401)).isEqualTo(JevReason.UPSTREAM_AUTH);
        assertThat(JevReason.forUpstreamStatus(422)).isEqualTo(JevReason.UPSTREAM_INVALID_REQUEST);
        assertThat(JevReason.forUpstreamStatus(500)).isEqualTo(JevReason.UPSTREAM_ERROR);
    }
}
