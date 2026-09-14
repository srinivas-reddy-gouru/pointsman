package dev.pointsman.gateway.exception;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import static org.assertj.core.api.Assertions.assertThat;

/** The connect-phase test the mapper and the sync retry share: only a send that never left counts. */
class ConnectionFailureTest {

    @Test
    void onlyAConnectPhaseFailureAnywhereInTheCauseChainMeansNothingWasSent() {
        assertThat(ConnectionFailure.nothingWasSent(new ProviderUnavailableException("p", "m",
                new ConnectException("Connection refused")))).isTrue();
        assertThat(ConnectionFailure.nothingWasSent(new ProviderUnavailableException("p", "m",
                new IllegalStateException("wrapped", new UnknownHostException("api.example"))))).isTrue();
        assertThat(ConnectionFailure.nothingWasSent(new IOException("connect: No route to host"))).isTrue();

        assertThat(ConnectionFailure.nothingWasSent(new ProviderTimeoutException("p", "m",
                new SocketTimeoutException("Read timed out")))).as("a read timeout was sent").isFalse();
        assertThat(ConnectionFailure.nothingWasSent(new IOException("Connection reset by peer")))
                .as("a reset happens after the request left").isFalse();
        assertThat(ConnectionFailure.nothingWasSent(new ProviderUnavailableException("p", "m", null)))
                .as("a 503 the provider answered").isFalse();
        assertThat(ConnectionFailure.nothingWasSent(null)).isFalse();
    }
}
