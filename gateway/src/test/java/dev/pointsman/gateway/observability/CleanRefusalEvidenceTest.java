package dev.pointsman.gateway.observability;

import dev.pointsman.gateway.tenancy.JournalRefusals;
import dev.pointsman.gateway.tenancy.UsageJournal;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

@Timeout(10)
class CleanRefusalEvidenceTest {
    @Test void typedReasonCannotBeInferredFromAnIoError() {
        assertThat(UsageJournal.admissionRefusalReason(JournalRefusals.admissionRefused("io_saturated"))).isEqualTo("io_saturated");
        assertThat(UsageJournal.admissionRefusalReason(new UsageJournal.JournalUnavailableException(new IOException("io_saturated"))))
                .isNull();
        assertThat(UsageJournal.admissionRefusalReason(new IOException("accounting_unavailable"))).isNull();
    }

    @Test void evidenceCarriesIdentityButMetricsDoNot() throws Exception {
        var meters = new SimpleMeterRegistry();
        var received = new LinkedBlockingQueue<CleanRefusalEvidence.Evidence>();
        try (var writer = new CleanRefusalEvidence(meters, 2, received::add)) {
            writer.start(); UUID id = UUID.randomUUID();
            assertThat(writer.offer(id, "admission_wait_timeout", "sync", 503)).isTrue();
            var evidence = received.poll(2, TimeUnit.SECONDS);
            assertThat(evidence).isNotNull();
            assertThat(evidence.requestId()).isEqualTo(id);
            assertThat(evidence.version()).isEqualTo(1);
            assertThat(evidence.sequence()).isEqualTo(1);
            assertThat(evidence.cleanupReturned()).isTrue();
            assertThat(meters.getMeters()).allSatisfy(m -> assertThat(m.getId().getTags())
                    .noneMatch(t -> t.getValue().contains(id.toString())));
        }
    }

    @Test void aBlockedSinkCannotHoldOffersAndOverflowIsVisible() throws Exception {
        var meters = new SimpleMeterRegistry();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var writer = new CleanRefusalEvidence(meters, 1, e -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
        })) {
            writer.start();
            try {
                assertThat(writer.offer(UUID.randomUUID(), "io_saturated", "stream", 503)).isTrue();
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(writer.offer(UUID.randomUUID(), "io_saturated", "stream", 503)).isTrue();
                assertThat(writer.offer(UUID.randomUUID(), "io_saturated", "stream", 503)).isFalse();
                assertThat(meters.get("gateway.journal.refusal.evidence.queued").gauge().value()).isEqualTo(1);
                assertThat(meters.get("gateway.journal.refusal.evidence").tag("outcome", "overflow").counter().count()).isEqualTo(1);
            } finally { release.countDown(); }
        }
    }

    @Test void failedSinkAndShutdownLoseEvidenceExplicitly() throws Exception {
        var meters = new SimpleMeterRegistry();
        var tried = new CountDownLatch(1);
        var writer = new CleanRefusalEvidence(meters, 1, e -> { tried.countDown(); throw new IllegalStateException("sink down"); });
        try {
            writer.start(); writer.offer(UUID.randomUUID(), "capacity", "sync", 400);
            assertThat(tried.await(2, TimeUnit.SECONDS)).isTrue();
        } finally { writer.close(); }
        assertThat(meters.get("gateway.journal.refusal.evidence").tag("outcome", "sink_failed").counter().count()).isEqualTo(1);
        assertThat(writer.offer(UUID.randomUUID(), "capacity", "sync", 400)).isFalse();
        assertThat(meters.get("gateway.journal.refusal.evidence").tag("outcome", "shutdown").counter().count()).isEqualTo(1);
    }

    @Test void invalidOrUnboundedVocabularyCannotEnterEvidence() {
        try (var writer = new CleanRefusalEvidence(new SimpleMeterRegistry(), 1, e -> { })) {
            assertThatThrownBy(() -> writer.offer(UUID.randomUUID(), "arbitrary payload", "sync", 503)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> writer.offer(UUID.randomUUID(), "io_saturated", "sync", 200)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> writer.offer(null, "io_saturated", "sync", 503)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
