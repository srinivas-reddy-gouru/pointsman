package dev.pointsman.gateway.quality;

import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.exception.QualityCascadeRefusedException;
import dev.pointsman.gateway.proxy.DynamicChatModelCache;
import dev.pointsman.gateway.proxy.OpenAiCompatibleProvider;
import dev.pointsman.gateway.quality.auxiliary.AuxAllowance;
import dev.pointsman.gateway.quality.auxiliary.AuxDispatch;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxAttempt;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger;
import dev.pointsman.gateway.quality.cascade.QualityCascade;
import dev.pointsman.gateway.quality.judge.EvidencePayload;
import dev.pointsman.gateway.quality.judge.QualityJudgeService;
import dev.pointsman.gateway.quality.routing.QualityRouteConstraint;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.ProviderCredentialPool;
import dev.pointsman.gateway.routing.ProviderHealthRegistry;
import dev.pointsman.gateway.routing.SingleAttemptDispatch;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Review 10, C4, at the WIRE: the real OpenAI-compatible adapter against a local HTTP stub, a provider row with TWO
 * credentials whose secrets differ, the real credential pool and a real Resilience4j breaker. The assertion is what the
 * upstream actually received (its Authorization header, its request count) - not that a predicate said yes.
 */
class QualityAuxDispatchWireTest {

    static final String PROVIDER = "stub-vendor";
    static final String MODEL = "stub-model";
    static final UUID KEY_A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    static final UUID KEY_B = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    HttpServer stub;
    final List<String> authorizations = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger status = new AtomicInteger(200);
    final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    final ModelRegistry registry = mock(ModelRegistry.class);
    RegistrySnapshot snapshot;
    final CooldownCache cooldowns = new CooldownCache(Optional.empty(), 60);
    ProviderCredentialPool pool;
    final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
            .slidingWindowSize(2).minimumNumberOfCalls(2).failureRateThreshold(50)
            .permittedNumberOfCallsInHalfOpenState(1).waitDurationInOpenState(Duration.ofMinutes(5)).build());
    final ProviderHealthRegistry health = mock(ProviderHealthRegistry.class);
    OpenAiCompatibleProvider adapter;
    SingleAttemptDispatch dispatch;
    final RouteCandidate target = RouteCandidate.of(PROVIDER, MODEL);

    @BeforeEach
    void up() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/v1/chat/completions", ex -> {
            authorizations.add(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] body = status.get() == 200 ? """
                    {"id":"c","object":"chat.completion","created":1720000000,"model":"stub-model",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"{\\"verdict\\":\\"pass\\",\\"severe\\":false}"},
                       "finish_reason":"stop"}],"usage":{"prompt_tokens":7,"completion_tokens":5,"total_tokens":12}}
                    """.getBytes(StandardCharsets.UTF_8) : "{\"error\":{\"message\":\"down\"}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status.get(), body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        stub.start();
        String base = "http://127.0.0.1:" + stub.getAddress().getPort();
        RegistrySnapshot.ProviderEntry row = new RegistrySnapshot.ProviderEntry(PROVIDER, "openai_compatible", base,
                Map.of(), Map.of(), 10_000, true, "env:HOME", true, List.of(
                new RegistrySnapshot.ProviderCredential(KEY_A, "primary", "env:HOME", true, true, null),
                new RegistrySnapshot.ProviderCredential(KEY_B, "second", "env:USER", true, true, null)));
        snapshot = new RegistrySnapshot(1L, Map.of(MODEL, new RegistrySnapshot.ModelEntry(PROVIDER, MODEL,
                new BigDecimal("0.001"), new BigDecimal("0.002"), 100_000, 256, Map.of(), null, null, List.of())),
                Map.of(), Map.of(), Map.of(PROVIDER, row));
        when(registry.snapshot()).thenAnswer(inv -> snapshot);
        when(health.isAvailable(anyString(), anyInt())).thenReturn(true);
        pool = new ProviderCredentialPool(cooldowns, () -> snapshot, null, new SimpleMeterRegistry());
        adapter = dev.pointsman.gateway.proxy.ProxyTestAdapters.openAiCompatible(PROVIDER, registry, cache);
        dispatch = new SingleAttemptDispatch(pool, breakers, health);
    }

    @AfterEach
    void down() {
        stub.stop(0);
        cache.shutdown();
    }

    void coolKeyA() {
        RegistrySnapshot.ProviderCredential a = snapshot.providers().get(PROVIDER).providerCredentials().get(0);
        pool.cooldown(target.id(), a);
    }

    static ChatCompletionRequest req() {
        return new ChatCompletionRequest(MODEL, List.of(new ChatMessage("user", "ping")), 16, 0.0, false);
    }

    // ── the seam itself ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void c4_theUpstreamReceivesTheLiveKeyNotTheCooledFirstMember() {
        coolKeyA();
        dispatch.complete(adapter, target, req());
        assertThat(authorizations).containsExactly("Bearer " + System.getenv("USER"));
        verify(health).recordOutbound(PROVIDER, ProviderCredentialPool.tallyKey(
                snapshot.providers().get(PROVIDER).providerCredentials().get(1)), 7, 5);
    }

    @Test
    void c4_anOpenBreakerRefusesBeforeAnythingIsSent() {
        breakers.circuitBreaker(PROVIDER).transitionToOpenState();
        assertThatThrownBy(() -> dispatch.complete(adapter, target, req()))
                .isInstanceOfSatisfying(SingleAttemptDispatch.NotDispatchedException.class,
                        e -> assertThat(e.reason()).isEqualTo("breaker_not_permitted"));
        assertThat(authorizations).isEmpty();
    }

    @Test
    void c4_anExhaustedHalfOpenProbeAllowanceRefusesAnotherProbe() {
        CircuitBreaker b = breakers.circuitBreaker(PROVIDER);
        b.transitionToOpenState();
        b.transitionToHalfOpenState();
        assertThat(b.tryAcquirePermission()).isTrue();                          // the one probe, taken elsewhere
        assertThatThrownBy(() -> dispatch.complete(adapter, target, req()))
                .isInstanceOf(SingleAttemptDispatch.NotDispatchedException.class);
        assertThat(authorizations).isEmpty();
    }

    @Test
    void c4_repeatedFailuresOpenTheBreakerAndThenNothingIsSent() {
        status.set(503);
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> dispatch.complete(adapter, target, req())).isNotInstanceOf(
                    SingleAttemptDispatch.NotDispatchedException.class);
        }
        assertThat(breakers.circuitBreaker(PROVIDER).getState()).isEqualTo(CircuitBreaker.State.OPEN);
        int sent = authorizations.size();
        assertThatThrownBy(() -> dispatch.complete(adapter, target, req()))
                .isInstanceOf(SingleAttemptDispatch.NotDispatchedException.class);
        assertThat(authorizations).hasSize(sent);
    }

    @Test
    void c4_aProviderAtItsOperationalCapacityIsNotSentTo() {
        when(health.isAvailable(anyString(), anyInt())).thenReturn(false);
        assertThatThrownBy(() -> dispatch.complete(adapter, target, req()))
                .isInstanceOfSatisfying(SingleAttemptDispatch.NotDispatchedException.class,
                        e -> assertThat(e.reason()).isEqualTo("provider_at_capacity"));
        assertThat(authorizations).isEmpty();
    }

    // ── every auxiliary caller goes through it ───────────────────────────────────────────────────────────────────

    /** Admits everything; records the settle so "nothing was sent" is visible. */
    static final class Ledger implements AuxAllowance {
        final List<String> log = Collections.synchronizedList(new ArrayList<>());

        public QualityAuxLedger.Result reserve(QualityAuxAttempt.Kind kind, String correlation, Long bound) {
            log.add("reserve " + kind + " " + bound);
            return new QualityAuxLedger.Admitted(UUID.randomUUID(), bound == null ? 0 : bound);
        }

        public boolean settle(UUID attemptId, Long actualMicros, boolean possiblySent, String note) {
            log.add("settle " + actualMicros + " sent=" + possiblySent + " " + note);
            return true;
        }
    }

    QualityCascade cascade(Ledger ledger, AuxDispatch how) {
        QualityProperties p = new QualityProperties(true, 10_000, 168, 60, 256, 20_000, 262_144, null,
                new QualityProperties.Aux(true, "ops", 10, 1_000_000, 1_000_000, 4, 1_000_000, 0, 60_000, null), null, null,
                new QualityProperties.Cascade(true, 1, 1_000_000, List.of("g"), "json-object", 5_000));
        QualityCascade c = new QualityCascade(p, ledger, n -> Optional.of(adapter), () -> snapshot, (pl, cand) -> null,
                Executors.newVirtualThreadPerTaskExecutor(), new SimpleMeterRegistry());
        c.setDispatch(how);
        return c;
    }

    static ChatCompletionResponse rejectedPrimary() {
        return new ChatCompletionResponse("p", "chat.completion", 1L, "cheap",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "not json"), "stop")), null);
    }

    QualityRouteConstraint constraint() {
        return new QualityRouteConstraint("d1", "g", "p", "pd", "pl", 1L, Set.of("cheap"), Map.of(), List.of(MODEL), null,
                null, 0.0, UUID.randomUUID(), "r", "1", "group_default");
    }

    dev.pointsman.gateway.routing.PipelineContext pinned() {
        return new dev.pointsman.gateway.routing.PipelineContext(snapshot, null,
                dev.pointsman.gateway.routing.Requirements.none(), null);
    }

    @Test
    void c4_theCascadeEscalationIsSentWithTheLiveKey() {
        coolKeyA();
        var released = cascade(new Ledger(), AuxDispatch.of(dispatch)).run("g", pinned(), req(), constraint(),
                rejectedPrimary(), r -> r);
        assertThat(released.escalated()).isTrue();
        assertThat(authorizations).containsExactly("Bearer " + System.getenv("USER"));
    }

    @Test
    void c4_aCascadeEscalationRefusedByTheBreakerIsReleasedAsUnsentAndNeverRetried() {
        breakers.circuitBreaker(PROVIDER).transitionToOpenState();
        Ledger ledger = new Ledger();
        assertThatThrownBy(() -> cascade(ledger, AuxDispatch.of(dispatch)).run("g", pinned(), req(), constraint(),
                rejectedPrimary(), r -> r)).isInstanceOf(QualityCascadeRefusedException.class);
        assertThat(authorizations).isEmpty();
        assertThat(ledger.log).anyMatch(l -> l.startsWith("settle null sent=false"));   // released, not unknown
        assertThat(ledger.log.stream().filter(l -> l.startsWith("reserve"))).hasSize(1);   // one attempt, no retry
    }

    @Test
    void c4_anUnwiredCallerRefusesInsteadOfSendingUngoverned() {
        assertThatThrownBy(() -> cascade(new Ledger(), AuxDispatch.UNWIRED).run("g", pinned(), req(), constraint(),
                rejectedPrimary(), r -> r)).isInstanceOf(QualityCascadeRefusedException.class);
        assertThat(authorizations).isEmpty();
    }

    @Test
    void c4_theJudgeIsSentWithTheLiveKeyToo() {
        coolKeyA();
        QualityProperties p = new QualityProperties(true, 10_000, 168, 60, 256, 20_000, 262_144, null,
                new QualityProperties.Aux(true, "ops", 10, 1_000_000, 1_000_000, 4, 1_000_000, 0, 60_000, null),
                new QualityProperties.Judge(true, PROVIDER, MODEL, 5_000, 8_192, 1, true), null, null);
        QualityJudgeService judge = new QualityJudgeService(p, new Ledger(), n -> Optional.of(adapter),
                Executors.newVirtualThreadPerTaskExecutor(), new SimpleMeterRegistry());
        judge.setRegistry(() -> snapshot);
        judge.setDispatch(AuxDispatch.of(dispatch));
        var outcome = judge.assess(EvidencePayload.capture("d1", "other-model", "fields", "3",
                List.of(new ChatMessage("user", "q")), "a", null, 8192));
        assertThat(outcome.status()).isEqualTo(QualityJudgeService.Status.COMPLETED);
        assertThat(authorizations).containsExactly("Bearer " + System.getenv("USER"));
    }

    // ── review 13, D2: no fall-through to the default key, and the probe permit survives a refusal ─────────────

    void coolKeyB() {
        pool.cooldown(target.id(), snapshot.providers().get(PROVIDER).providerCredentials().get(1));
    }

    @Test
    void d2_theLastKeyCoolingBetweenTheChecksDispatchesNothing() {
        coolKeyA();
        dispatch.setProbes(this::coolKeyB, null);                 // a concurrent 429 cools the last live key, right here
        assertThatThrownBy(() -> dispatch.complete(adapter, target, req()))
                .isInstanceOf(SingleAttemptDispatch.NotDispatchedException.class);
        assertThat(authorizations).as("no request at all - in particular none with the default (first) key").isEmpty();
    }

    @Test
    void d2_aSelectedKeyRemovedBeforeTheAdapterResolvesItIsNeverReplacedByTheDefaultKey() {
        coolKeyA();                                               // only key B is live, so B is selected
        RegistrySnapshot.ProviderEntry row = snapshot.providers().get(PROVIDER);
        RegistrySnapshot withoutB = new RegistrySnapshot(2L, snapshot.models(), Map.of(), Map.of(), Map.of(PROVIDER,
                new RegistrySnapshot.ProviderEntry(row.name(), row.adapterType(), row.baseUrl(), row.quirks(),
                        row.extraHeaders(), row.timeoutMs(), true, row.credentialRef(), true,
                        List.of(row.providerCredentials().get(0)))));
        dispatch.setProbes(null, () -> snapshot = withoutB);     // an operator deletes key B mid-attempt
        assertThatThrownBy(() -> dispatch.complete(adapter, target, req())).isNotNull();
        assertThat(authorizations).as("the default key must not stand in for the removed one").isEmpty();
    }

    @Test
    void d2_aRefusalAfterTheProbePermitWasTakenGivesThePermitBack() {
        CircuitBreaker b = breakers.circuitBreaker(PROVIDER);
        b.transitionToOpenState();
        b.transitionToHalfOpenState();                            // exactly one probe permit
        coolKeyA();
        RegistrySnapshot.ProviderEntry row = snapshot.providers().get(PROVIDER);
        RegistrySnapshot original = snapshot;
        RegistrySnapshot withoutB = new RegistrySnapshot(2L, snapshot.models(), Map.of(), Map.of(), Map.of(PROVIDER,
                new RegistrySnapshot.ProviderEntry(row.name(), row.adapterType(), row.baseUrl(), row.quirks(),
                        row.extraHeaders(), row.timeoutMs(), true, row.credentialRef(), true,
                        List.of(row.providerCredentials().get(0)))));
        dispatch.setProbes(null, () -> snapshot = withoutB);
        assertThatThrownBy(() -> dispatch.complete(adapter, target, req())).isNotNull();   // refused, nothing sent
        assertThat(authorizations).isEmpty();
        snapshot = original;
        dispatch.setProbes(null, null);
        dispatch.complete(adapter, target, req());                // the probe permit is still there to take
        assertThat(authorizations).containsExactly("Bearer " + System.getenv("USER"));
        assertThat(b.getState()).isEqualTo(CircuitBreaker.State.CLOSED);   // one success recorded, not two outcomes
    }

    @Test
    void d2_anUnpooledCodeBackedAdapterStillSendsWithItsOwnKey() {
        RegistrySnapshot.ProviderEntry row = snapshot.providers().get(PROVIDER);
        snapshot = new RegistrySnapshot(3L, snapshot.models(), Map.of(), Map.of(), Map.of(PROVIDER,
                new RegistrySnapshot.ProviderEntry(row.name(), row.adapterType(), row.baseUrl(), row.quirks(),
                        row.extraHeaders(), row.timeoutMs(), true, "env:HOME", true)));   // a pool of one, no ids
        dispatch.complete(adapter, target, req());
        assertThat(authorizations).hasSize(1);
    }
}
