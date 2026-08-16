package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SingleFlightTest {

    private static ChatCompletionResponse resp(String content) {
        return new ChatCompletionResponse("id", "chat.completion", 1L, "m",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")), new Usage(1, 1, 2));
    }

    @Test
    void coalescesConcurrentIdenticalWorkIntoOneProviderCall() throws Exception {
        SingleFlight sf = new SingleFlight(5_000);
        AtomicInteger providerCalls = new AtomicInteger(0);

        Supplier<ChatCompletionResponse> slowWork = () -> {
            providerCalls.incrementAndGet();
            try {
                Thread.sleep(300); // hold the leader so the others pile up as followers
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return resp("shared answer");
        };

        int n = 6;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CyclicBarrier startTogether = new CyclicBarrier(n);
        List<Future<SingleFlight.Outcome>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                startTogether.await();
                return sf.run("same-key", slowWork);
            }));
        }

        List<SingleFlight.Outcome> outcomes = new ArrayList<>();
        for (Future<SingleFlight.Outcome> f : futures) {
            outcomes.add(f.get(5, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(providerCalls.get()).isEqualTo(1);                 // exactly one provider call for all 6
        assertThat(outcomes).allSatisfy(o ->
                assertThat(o.response().choices().get(0).message().content()).isEqualTo("shared answer"));
        long coalesced = outcomes.stream().filter(SingleFlight.Outcome::coalesced).count();
        assertThat(coalesced).isEqualTo(n - 1);                       // 1 leader + (n-1) followers
    }

    @Test
    void differentKeysAreNotCoalesced() {
        SingleFlight sf = new SingleFlight(5_000);
        AtomicInteger calls = new AtomicInteger(0);

        sf.run("a", () -> { calls.incrementAndGet(); return resp("a"); });
        sf.run("b", () -> { calls.incrementAndGet(); return resp("b"); });

        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void leaderExceptionPropagatesToItsOwnCaller() {
        SingleFlight sf = new SingleFlight(5_000);
        assertThatThrownBy(() -> sf.run("k", () -> {
            throw new IllegalStateException("provider boom");
        })).isInstanceOf(IllegalStateException.class).hasMessage("provider boom");
    }
}
