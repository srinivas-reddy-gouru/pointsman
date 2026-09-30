package dev.pointsman.gateway.observability;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Follow-up 2: the refusal stage timer is bounded - three fixed tag keys, closed values, never a request identity. */
class JournalRefusalDiagnosticsTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final JournalRefusalDiagnostics diagnostics = new JournalRefusalDiagnostics(meters);

    private static Exception refusal() {
        return dev.pointsman.gateway.tenancy.JournalRefusals.admissionRefused("io_saturated");
    }

    @Test
    void aSyncRefusalRecordsEveryStageUnderBoundedTagsOnly() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        UUID id = UUID.randomUUID();
        request.setAttribute(RequestCorrelationFilter.GATEWAY_REQUEST_ID, id);
        request.setAttribute(RequestCorrelationFilter.REQUEST_START_MS, System.currentTimeMillis() - 1_500);
        diagnostics.refusedInController(request, refusal(), System.currentTimeMillis() - 1_000, 2_000_000);
        diagnostics.completedSync(request, "written", 900_000_000);

        var timers = meters.find("gateway.journal.refusal.stage").timers();
        assertThat(timers).extracting(t -> t.getId().getTag("stage"))
                .containsExactlyInAnyOrder("to_refusal", "abandon", "failure_row", "total");
        for (var t : timers) {
            assertThat(t.getId().getTags()).extracting(io.micrometer.core.instrument.Tag::getKey)
                    .containsExactlyInAnyOrder("stage", "path", "outcome");
            assertThat(t.getId().getTags()).noneMatch(tag -> tag.getValue().contains(id.toString()));
            assertThat(t.count()).isEqualTo(1);
        }
        assertThat(request.getAttribute(JournalRefusalDiagnostics.TO_REFUSAL_MS)).isInstanceOf(Long.class);
    }

    @Test
    void aNonRefusalIsNotTimed() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(RequestCorrelationFilter.REQUEST_START_MS, System.currentTimeMillis());
        diagnostics.refusedInController(request, new IllegalStateException("other"), System.currentTimeMillis(), 1);
        assertThat(meters.getMeters()).isEmpty();
        assertThat(JournalRefusalDiagnostics.isAdmissionRefusal(new IllegalStateException())).isFalse();
        assertThat(JournalRefusalDiagnostics.isAdmissionRefusal(refusal())).isTrue();
    }

    @Test
    void theStreamPathUsesTheSameTagKeys() {
        diagnostics.completedStream(System.currentTimeMillis() - 10, UUID.randomUUID(), "refused", 1_000);
        Set<String> keys = meters.find("gateway.journal.refusal.stage").timers().stream().map(Meter::getId)
                .flatMap(i -> i.getTags().stream()).map(io.micrometer.core.instrument.Tag::getKey).collect(Collectors.toSet());
        assertThat(keys).containsExactlyInAnyOrder("stage", "path", "outcome");
    }
}
