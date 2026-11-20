package dev.pointsman.gateway.exception;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import static org.assertj.core.api.Assertions.assertThat;

/** The connect-phase proof the sync retry and the NOT_SENT delivery fact share: typed evidence only. */
class ConnectionFailureTest {

    /** Netty's refused-connection type is a package-private subclass of ConnectException; this stands in for it. */
    private static final class AnnotatedConnectLike extends ConnectException {
        AnnotatedConnectLike() {
            super("Connection refused: localhost/127.0.0.1:11434");
        }
    }

    @Test
    void onlyATypedConnectPhaseFailureAnywhereInTheCauseChainMeansNothingWasSent() {
        assertThat(ConnectionFailure.nothingWasSent(new ProviderUnavailableException("p", "m",
                new ConnectException("Connection refused")))).isTrue();
        assertThat(ConnectionFailure.nothingWasSent(new ProviderUnavailableException("p", "m",
                new IllegalStateException("wrapped", new AnnotatedConnectLike())))).as("the streaming client's shape").isTrue();
        assertThat(ConnectionFailure.nothingWasSent(new IllegalStateException("wrapped",
                new UnknownHostException("api.example")))).isTrue();
        assertThat(ConnectionFailure.nothingWasSent(new NoRouteToHostException("no route"))).isTrue();

        assertThat(ConnectionFailure.nothingWasSent(new IOException("connect: No route to host")))
                .as("a message that reads like a connect failure is not proof nothing was sent").isFalse();
        assertThat(ConnectionFailure.nothingWasSent(new IOException("Connection refused")))
                .as("untyped, however it reads").isFalse();
        assertThat(ConnectionFailure.nothingWasSent(new ProviderTimeoutException("p", "m",
                new SocketTimeoutException("Read timed out")))).as("a read timeout was sent").isFalse();
        assertThat(ConnectionFailure.nothingWasSent(new IOException("Connection reset by peer")))
                .as("a reset happens after the request left").isFalse();
        assertThat(ConnectionFailure.nothingWasSent(new ProviderUnavailableException("p", "m", null)))
                .as("a 503 the provider answered").isFalse();
        assertThat(ConnectionFailure.nothingWasSent(null)).isFalse();
    }
}
