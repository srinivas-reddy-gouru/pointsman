package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.observability.GatewayTracing;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.Requirements;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * O-1 (G-B) — the budget span-EVENT vocabulary, proven at the seam that owns it: the REAL
 * {@link RequestBudgetGate} emits {@code budget.reserved} / {@code budget.reconciled} /
 * {@code budget.released} on the CURRENT span (the attempt span in production), with the amounts as
 * span tags. The {@code BudgetGate.NONE} no-op emits nothing by construction, so the Redis-off path
 * stays event-silent — asserted here too.
 *
 * <p>A real in-memory OTel SDK + the Micrometer bridge (no Spring context): the same wiring Boot
 * gives {@link GatewayTracing} in production, capture included.
 *
 * <p>Mutation (flip-to-red): remove the {@code budget.reserved} emission in
 * {@code RequestBudgetGate.reserve} → {@link #reserveEmitsTheReservedEventWithAmounts()} reddens.
 */
class BudgetSpanEventsTest {

    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private final SdkTracerProvider sdk = SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
    private final GatewayTracing tracing = new GatewayTracing(
            new org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.Tracer>() {
                @Override
                public io.micrometer.tracing.Tracer getIfAvailable() {
                    return new OtelTracer(sdk.get("test"), new OtelCurrentTraceContext(), event -> { });
                }
            }, new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), true);

    private final AffordabilityFilter affordability = mock(AffordabilityFilter.class);
    private final RegistrySnapshot snapshot = mock(RegistrySnapshot.class);

    @AfterEach
    void shutDown() {
        sdk.close();
    }

    private RequestBudgetGate gate() {
        when(affordability.estCost(anyString(), any(), any(), anyLong(), anyLong()))
                .thenReturn(new BigDecimal("0.05"));
        when(snapshot.isPriced(anyString())).thenReturn(true);
        // UNSPOKEN with a healthy store: no budget configured -> admitted, events still emitted
        return new RequestBudgetGate(affordability, new SimpleMeterRegistry(),
                null, Requirements.none(), snapshot, 10, 10, Optional.empty(), tracing,
                RuleCostVerdict.UNSPOKEN, false, null);
    }

    private SpanData spanNamed(String name) {
        return exporter.getFinishedSpanItems().stream()
                .filter(s -> s.getName().equals(name)).findFirst().orElseThrow();
    }

    private static List<String> eventNames(SpanData s) {
        return s.getEvents().stream().map(e -> e.getName()).toList();
    }

    private static String str(SpanData s, String key) {
        return s.getAttributes().get(AttributeKey.stringKey(key));
    }

    @Test
    void reserveEmitsTheReservedEventWithAmounts() {
        RequestBudgetGate g = gate();
        tracing.in("attempt-fixture", span -> g.reserve("m-priced"));

        SpanData attempt = spanNamed("attempt-fixture");
        assertThat(eventNames(attempt)).contains("budget.reserved");
        assertThat(str(attempt, "pointsman.budget.reserved_usd")).isEqualTo("0.05");
        assertThat(str(attempt, "pointsman.budget.model")).isEqualTo("m-priced");
    }

    @Test
    void reconcileWithRealUsageEmitsReconciledWithTheActualCost() {
        RequestBudgetGate g = gate();
        when(snapshot.cost(anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt())).thenReturn(new BigDecimal("0.03"));
        tracing.in("attempt-fixture", span -> {
            g.reserve("m-priced").reconcile(10, 5);
            return null;
        });

        SpanData attempt = spanNamed("attempt-fixture");
        assertThat(eventNames(attempt)).contains("budget.reserved", "budget.reconciled");
        assertThat(str(attempt, "pointsman.budget.actual_usd")).isEqualTo("0.03");
    }

    @Test
    void zeroUsageReconcileAndReleaseBothEmitReleased() {
        RequestBudgetGate g = gate();
        when(snapshot.cost(anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt())).thenReturn(BigDecimal.ZERO);
        tracing.in("failed-attempt", span -> {
            g.reserve("m-priced").reconcile(0, 0);   // the failed-attempt refund
            return null;
        });
        tracing.in("released-attempt", span -> {
            g.reserve("m-priced").release();         // never dispatched
            return null;
        });

        assertThat(eventNames(spanNamed("failed-attempt"))).contains("budget.released");
        assertThat(eventNames(spanNamed("released-attempt"))).contains("budget.released");
    }

    @Test
    void theNoOpGateEmitsNothing() {
        tracing.in("noop-attempt", span -> {
            BudgetGate.NONE.reserve("m").reconcile(10, 5);
            BudgetGate.NONE.reserve("m").release();
            return null;
        });

        assertThat(eventNames(spanNamed("noop-attempt")))
                .as("Redis-off (NONE gate) emits no budget events — silence, not half-truths")
                .isEmpty();
    }
}
