package dev.pointsman.gateway.api;

import dev.pointsman.gateway.api.dto.*;
import dev.pointsman.gateway.cache.*;
import dev.pointsman.gateway.guardrail.*;
import dev.pointsman.gateway.pipeline.*;
import dev.pointsman.gateway.routing.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class CoalescedOutputPolicyTest {
    @Test
    void followerGuardsItsDeliveryAndPaysNothingForTheLeadersAttempt() throws Exception {
        var request = new ChatCompletionRequest("m", List.of(new ChatMessage("user", "question")), 20, null, false);
        var raw = new ChatCompletionResponse("id", "chat.completion", 0, "m",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "private"), "stop")), new Usage(2, 2, 4));
        var redacted = raw.withChoices(List.of(new ChatChoice(0, new ChatMessage("assistant", "[redacted]"), "stop")));
        var controller = mock(ChatCompletionsController.class, CALLS_REAL_METHODS);
        var cache = mock(CacheService.class);
        var guard = mock(GuardrailService.class);
        ReflectionTestUtils.setField(controller, "cacheService", cache);
        ReflectionTestUtils.setField(controller, "guardrailService", guard);
        ReflectionTestUtils.setField(controller, "meters", new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        var execution = Arrays.stream(ChatCompletionsController.class.getDeclaredClasses())
                .filter(c -> c.getSimpleName().equals("Execution")).findFirst().orElseThrow();
        var constructor = execution.getDeclaredConstructors()[0]; constructor.setAccessible(true);
        var paid = ExecutionResult.upstream("m", UUID.randomUUID(), UUID.randomUUID(), raw.usage(), BigDecimal.ONE);
        Object leader = constructor.newInstance(raw, paid);
        when(cache.lookup(any(), anyString(), any(), any(), any(), any())).thenReturn(CacheResult.miss());
        when(cache.computeWithSingleFlight(any(), anyString(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new SingleFlight.Shared<>(leader, true));
        when(guard.applyOutput(eq(raw), eq(request), eq("org"), isNull(), isNull(), any())).thenReturn(redacted);
        var billed = new AtomicReference<ExecutionResult>();
        Object result = ReflectionTestUtils.invokeMethod(controller, "completeGuarded", request, "org", null,
                CacheService.CacheControl.DEFAULT, null, null, new org.springframework.mock.web.MockHttpServletResponse(),
                null, Map.of(), new RoutingOutcome.Capture(), mock(PipelineContext.class), null, null,
                new GuardrailOutcome(), billed, null, dev.pointsman.gateway.registry.GenerationScope.NONE);   // R8 admission: used only on a cache hit, and this is a share
        assertThat((Object) ReflectionTestUtils.invokeMethod(result, "response")).isSameAs(redacted);
        assertThat(billed.get().origin()).isEqualTo(ExecutionResult.Origin.COALESCED);
        assertThat(billed.get().cost()).isZero();
        assertThat(billed.get().attemptId()).isEqualTo(paid.attemptId());
        verify(guard).applyOutput(eq(raw), eq(request), eq("org"), isNull(), isNull(), any());
    }
}
