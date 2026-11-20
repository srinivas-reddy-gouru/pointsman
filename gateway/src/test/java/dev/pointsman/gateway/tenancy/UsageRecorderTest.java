package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.registry.TestRegistries;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Unit tests for {@link UsageRecorder} (invoked directly, so it runs synchronously). */
class UsageRecorderTest {
    private static boolean journalRecordExists(java.nio.file.Path root, String name) {
        try (var paths = java.nio.file.Files.walk(root, 2)) {
            return paths.anyMatch(p -> p.getFileName().toString().equals(name));
        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }


    private final UsageEventRepository repo = mock(UsageEventRepository.class);

    private final UUID orgId = UUID.randomUUID();
    private final UUID appId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private final UUID keyId = UUID.randomUUID();

    private IdentityBundle bundle() {
        return dev.pointsman.gateway.identity.TestBundles.bundle(keyId, true, orgId, appId, userId, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of());
    }

    /**
     * A real yaml-seeded snapshot (the cold-boot production path): gpt-4o-mini owned by openai
     * (the provider-fallback seed), deepseek-chat owned by deepseek (a registry-only provider,
     * declared via the catalog — the case the legacy prefix scan recorded as "unknown").
     */
    private UsageRecorder recorder() {
        return new UsageRecorder(repo, TestRegistries.seeded(
                new CatalogProperties(Map.of("deepseek-chat", new CatalogProperties.ModelMetadata(
                        "deepseek", null, null, null, null, null, null, null))),
                null, null, null,
                new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2")));
    }

    @Test
    void recordsTheFullIdentityChainTokensCostAndProvider() {
        recorder().recordNewPath(bundle(), "gpt-4o-mini", new Usage(1000, 500, 1500),
                new BigDecimal("0.00045"), false);

        ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo).save(captor.capture());
        UsageEvent e = captor.getValue();
        assertThat(e.getOrgId()).isEqualTo(orgId);
        assertThat(e.getAppId()).isEqualTo(appId);
        assertThat(e.getUserId()).isEqualTo(userId);
        assertThat(e.getApiKeyId()).isEqualTo(keyId);
        assertThat(e.getModel()).isEqualTo("gpt-4o-mini");
        assertThat(e.getProvider()).isEqualTo("openai");
        assertThat(e.getTotalTokens()).isEqualTo(1500);
        // The cost is the value passed FROM the reconcile point — recorded verbatim, never recomputed,
        // so the ledger row always equals what the budget counter was charged.
        assertThat(e.getCostUsd()).isEqualByComparingTo("0.00045");
        assertThat(e.isCacheHit()).isFalse();
    }

    // ── N5 (17 Oct 2026): the ledger names the deployment that served, never the registry's owner ────────

    private UsageEvent saved() {
        ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo).save(captor.capture());
        return captor.getValue();
    }

    /** The audit's E3 shape: one model behind two providers. The registry row says openai owns gpt-4o-mini; the send
     *  went to a second deployment, and the row must say so. */
    @Test
    void n5_aSettlementNamesTheDeploymentThatServedNotTheRegistryOwner() {
        UUID attempt = UUID.randomUUID();
        recorder().record(bundle(), dev.pointsman.gateway.pipeline.ExecutionResult.upstream("gpt-4o-mini",
                "openai-second", null, attempt, new Usage(10, 5, 15), new BigDecimal("0.00001")),
                200, null, null, 12L);
        UsageEvent e = saved();
        assertThat(e.getProvider()).isEqualTo("openai-second");
        assertThat(e.getModel()).isEqualTo("gpt-4o-mini");
        assertThat(e.getCostUsd()).isEqualByComparingTo("0.00001");
    }

    @Test
    void n5_aCoalescedDeliveryNamesItsLeadersDeploymentAndSpendsNothing() {
        var leader = dev.pointsman.gateway.pipeline.ExecutionResult.upstream("gpt-4o-mini", "openai-second", null,
                UUID.randomUUID(), new Usage(10, 5, 15), new BigDecimal("0.00001"));
        recorder().record(bundle(), leader.asCoalesced(), 200, null, null, 3L);
        UsageEvent e = saved();
        assertThat(e.getProvider()).isEqualTo("openai-second");
        assertThat(e.getCostUsd()).isEqualByComparingTo("0");
    }

    @Test
    void n5_aCacheHitNamesNoProviderBecauseNoneServedIt() {
        recorder().record(bundle(), dev.pointsman.gateway.pipeline.ExecutionResult.cache("gpt-4o-mini",
                new Usage(10, 5, 15)), 200, null, null, 1L);
        assertThat(saved().getProvider()).as("not the registry owner: no send was made").isNull();
    }

    @Test
    void n5_aFailureNamesTheLastDispatchedDeploymentOrNoneWhenNothingWasSent() {
        recorder().recordFailure(bundle(), "gpt-4o-mini", null, 503, "budget_recovering", 2L, null,
                RequestIdentity.NONE);
        assertThat(saved().getProvider()).as("refused before any send").isNull();
    }

    @Test
    void n5_anUnsettledStreamNamesTheDeploymentWhoseStreamWasSubscribed() {
        recorder().recordUnsettled(bundle(), "gpt-4o-mini", "openai-second", 100, new BigDecimal("0.00002"), 5L,
                null, null, UUID.randomUUID(), RequestIdentity.NONE, 499, null);
        assertThat(saved().getProvider()).isEqualTo("openai-second");
    }

    @Test
    void cacheHitCostsNothingButIsStillLogged() {
        recorder().recordNewPath(bundle(), "gpt-4o-mini", new Usage(1000, 500, 1500),
                new BigDecimal("0.00045"), true);

        ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo).save(captor.capture());
        assertThat(captor.getValue().getCostUsd()).isEqualByComparingTo("0");   // a hit incurs no spend
        assertThat(captor.getValue().isCacheHit()).isTrue();
    }

    @Test
    void nullBundleIsNotRecorded() {
        recorder().recordNewPath(null, "gpt-4o-mini", new Usage(1, 1, 2), BigDecimal.ONE, false);

        verify(repo, never()).save(any());
    }

    @Test
    void aRepositoryFailureIsSwallowedNeverPropagated() {
        doThrow(new RuntimeException("db down")).when(repo).save(any());

        // Accounting must never break a user's request — the failure is logged, not thrown.
        assertThatCode(() -> recorder().recordNewPath(bundle(), "gpt-4o-mini",
                new Usage(1, 1, 2), BigDecimal.ONE, false))
                .doesNotThrowAnyException();
    }

    @Test
    void registryOnlyProviderResolvesFromTheSnapshotNotUnknown() {
        // THE FIX: deepseek-chat has no code adapter whose prefix supports() it — the legacy
        // scan recorded "unknown" for every such launch provider (DeepSeek/Grok/Groq/Gemini).
        // The snapshot knows its owner. Mutation M-PREFIX (revert to the supports() scan) → red.
        recorder().recordNewPath(bundle(), "deepseek-chat", new Usage(10, 5, 15),
                new BigDecimal("0.00002"), false);

        ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo).save(captor.capture());
        assertThat(captor.getValue().getProvider()).isEqualTo("deepseek");
    }

    @Test
    void aModelTheSnapshotDoesNotKnowRecordsTheHonestUnknown() {
        // The RARE fallback (a model deleted between serve and this async record): still a row,
        // provider "unknown", no crash. Mutation M-THROW (throw instead of falling back) → red.
        assertThatCode(() -> recorder().recordNewPath(bundle(), "ghost-model-9",
                new Usage(1, 1, 2), BigDecimal.ONE, false))
                .doesNotThrowAnyException();

        ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo).save(captor.capture());
        assertThat(captor.getValue().getProvider()).isEqualTo("unknown");
    }

    @Test
    void missingUsageRecordsZeroTokens() {
        recorder().recordNewPath(bundle(), "gpt-4o-mini", null, BigDecimal.ZERO, false);

        ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo).save(captor.capture());
        assertThat(captor.getValue().getTotalTokens()).isZero();
    }

    // ── Slice S3: the settled record precedes the delivery transaction, which precedes the record's removal ──────

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path journalDir;

    private UsageRecorder journaled(UsageJournal journal, SettlementDelivery delivery, io.micrometer.core.instrument.simple.SimpleMeterRegistry meters) {
        UsageRecorder recorder = recorder();
        recorder.configureDelivery(journal, null);
        recorder.configureSettlement(delivery, meters);
        return recorder;
    }

    private static SettlementReservation reservation() {
        return SettlementTestEvents.reservation("t1", 3,
                SettlementTestEvents.counter(UUID.randomUUID(), "{t1}:limitrule:k:2026-09", "2026-09", 1_000_000, 3, "APPLIED"));
    }

    private dev.pointsman.gateway.pipeline.ExecutionResult served() {
        return dev.pointsman.gateway.pipeline.ExecutionResult.estimated("gpt-4o-mini", null, UUID.randomUUID(), 25, 50,
                new BigDecimal("0.000035"));
    }

    @Test
    void theRecordIsFsyncedBeforeTheDeliveryAndRemovedAfterIt() throws Exception {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        UsageJournal journal = new UsageJournal(repo, meters, journalDir.toString(), 10);
        UUID request = UUID.randomUUID();
        java.util.List<String> order = new java.util.ArrayList<>();
        SettlementDelivery delivery = new SettlementDelivery() {
            @Override public boolean enabled() { return true; }
            @Override public Result deliver(UsageEvent event, UsageEventRepository ledger) {
                order.add("deliver:record-on-disk=" + journalRecordExists(journalDir, request + ".json")
                        + ":block=" + (event.getSettlement() != null) + ":event=" + event.getEventId().equals(request));
                return Result.SETTLED;
            }
        };
        journaled(journal, delivery, meters).record(bundle(), new RequestIdentity(request, "c-1"), served(), 200, null, "trace", 5L, reservation());
        assertThat(order).containsExactly("deliver:record-on-disk=true:block=true:event=true");
        assertThat(journalRecordExists(journalDir, request + ".json")).as("S2: removed after the commit").isFalse();
        verify(repo, never()).save(any());   // the delivery wrote the row, not the recorder
        journal.close();
    }

    @Test
    void aFailedDeliveryKeepsTheRecordCountsItAndNeverFailsTheRequest() throws Exception {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        UsageJournal journal = new UsageJournal(repo, meters, journalDir.toString(), 10);
        UUID request = UUID.randomUUID();
        SettlementDelivery delivery = new SettlementDelivery() {
            @Override public boolean enabled() { return true; }
            @Override public Result deliver(UsageEvent event, UsageEventRepository ledger) { throw new IllegalStateException("commit acknowledgement lost"); }
        };
        assertThatCode(() -> journaled(journal, delivery, meters).record(bundle(), new RequestIdentity(request, "c-1"), served(), 200, null, "trace", 5L, reservation()))
                .doesNotThrowAnyException();
        assertThat(journalRecordExists(journalDir, request + ".json")).as("the record stays for replay").isTrue();
        assertThat(meters.counter("gateway.usage.settlement.delivery_failures").count()).isEqualTo(1);
        journal.close();
    }

    /** N5, regression 5 (journal replay): the deployment the settlement named survives the journal - the record holds
     *  the row as built and replay writes that row, never a provider re-derived from the registry at replay time. */
    @Test
    void n5_aJournalReplayKeepsTheDeploymentTheSettlementNamed() throws Exception {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        UsageJournal journal = new UsageJournal(repo, meters, journalDir.toString(), 10);
        UUID request = UUID.randomUUID();
        SettlementDelivery delivery = new SettlementDelivery() {
            @Override public boolean enabled() { return true; }
            @Override public Result deliver(UsageEvent event, UsageEventRepository ledger) { throw new AssertionError("left for replay"); }
        };
        journaled(journal, delivery, meters).record(bundle(), new RequestIdentity(request, "c-1"),
                dev.pointsman.gateway.pipeline.ExecutionResult.estimated("gpt-4o-mini", "openai-second", null,
                        UUID.randomUUID(), 25, 50, new BigDecimal("0.000035")), 200, null, "trace", 5L, null);
        journal.replay();
        ArgumentCaptor<UsageEvent> replayed = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo, org.mockito.Mockito.atLeastOnce()).saveAndFlush(replayed.capture());
        assertThat(replayed.getAllValues()).anySatisfy(e -> {
            assertThat(e.getEventId()).isEqualTo(request);
            assertThat(e.getProvider()).as("not the registry owner, openai").isEqualTo("openai-second");
        });
        journal.close();
    }

    @Test
    void aRowThatSettlesNothingTakesTheJournalPathItAlwaysTook() throws Exception {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        UsageJournal journal = new UsageJournal(repo, meters, journalDir.toString(), 10);
        UUID request = UUID.randomUUID();
        SettlementDelivery delivery = new SettlementDelivery() {
            @Override public boolean enabled() { return true; }
            @Override public Result deliver(UsageEvent event, UsageEventRepository ledger) { throw new AssertionError("nothing to settle"); }
        };
        journaled(journal, delivery, meters).record(bundle(), new RequestIdentity(request, "c-1"), served(), 200, null, "trace", 5L, null);
        assertThat(journalRecordExists(journalDir, request + ".json")).as("left for the asynchronous replay").isTrue();
        journal.close();
    }

    @Test
    void aDeliveryThatHoldsEvidenceKeepsTheRecordOnTheRequestPathToo() throws Exception {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        UsageJournal journal = new UsageJournal(repo, meters, journalDir.toString(), 10);
        UUID request = UUID.randomUUID();
        SettlementDelivery delivery = new SettlementDelivery() {
            @Override public boolean enabled() { return true; }
            @Override public Result deliver(UsageEvent event, UsageEventRepository ledger) { return Result.EVIDENCE_HELD; }
        };
        journaled(journal, delivery, meters).record(bundle(), new RequestIdentity(request, "c-1"), served(), 200, null, "trace", 5L, reservation());
        assertThat(journalRecordExists(journalDir, request + ".json")).as("never acknowledged: the evidence stays").isTrue();
        assertThat(meters.counter("gateway.usage.settlement.evidence_held").count()).isEqualTo(1);
        journal.close();
    }
}
