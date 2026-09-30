package dev.pointsman.gateway.streaming;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/** Accepted work is exported (bounded-journal round, 28 September 2026): the gauge is the ticket count itself. */
class StreamSettlementAcceptedGaugeTest {
    @Test void acceptedOutstandingFollowsOpenTickets() {
        var meters = new SimpleMeterRegistry();
        var executor = new StreamSettlementExecutor(1000);
        executor.setMeterRegistry(meters);
        var gauge = meters.get("gateway.requests.accepted_outstanding").gauge();
        var first = executor.accept();
        var second = executor.accept();
        assertThat(gauge.value()).isEqualTo(2);
        first.close(); first.close();
        assertThat(gauge.value()).isEqualTo(1);
        executor.settle(second, () -> assertThat(meters.get("gateway.stream.settlements.in_flight").gauge().value()).isEqualTo(1));
        assertThat(gauge.value()).isZero();
        assertThat(meters.get("gateway.stream.settlements.in_flight").gauge().value()).isZero();
    }
}
