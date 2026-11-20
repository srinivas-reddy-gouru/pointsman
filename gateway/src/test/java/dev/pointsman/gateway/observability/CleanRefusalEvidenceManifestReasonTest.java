package dev.pointsman.gateway.observability;

import dev.pointsman.gateway.pipeline.RequestAdmission;
import dev.pointsman.gateway.exception.AdmissionUnrecordedException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Fast-refusal (9 Nov 2026, stage 147): every reason RequestAdmission.cleanPreSendRefusalReason can produce must be accepted
 *  by the evidence component's closed vocabulary; a rejected reason throws INTO the controller's catch and becomes a 502. */
class CleanRefusalEvidenceManifestReasonTest {
    @Test
    void theManifestReasonIsAcceptedAndEmitted() throws Exception {
        List<CleanRefusalEvidence.Evidence> sink = new ArrayList<>();
        try (CleanRefusalEvidence evidence = new CleanRefusalEvidence(new SimpleMeterRegistry(), 16, sink::add)) {
            evidence.start();   // @PostConstruct in the container; the drain thread is what delivers to the sink
            String reason = RequestAdmission.cleanPreSendRefusalReason(new AdmissionUnrecordedException("x"));
            assertThat(reason).isEqualTo("manifest_unrecorded");
            assertThat(evidence.offer(UUID.randomUUID(), reason, "sync", 503)).isTrue();
            long end = System.nanoTime() + 2_000_000_000L;
            while (sink.isEmpty() && System.nanoTime() < end) Thread.sleep(10);
            assertThat(sink).hasSize(1);
            assertThat(sink.get(0).reason()).isEqualTo("manifest_unrecorded");
        }
    }

    @Test
    void anUnknownReasonIsStillRefused() {
        try (CleanRefusalEvidence evidence = new CleanRefusalEvidence(new SimpleMeterRegistry(), 16, e -> {})) {
            assertThatThrownBy(() -> evidence.offer(UUID.randomUUID(), "not_a_reason", "sync", 503)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
