package io.illg.gateway.tenancy;

import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.config.CatalogProperties;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.registry.TestRegistries;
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

    private final UsageEventRepository repo = mock(UsageEventRepository.class);

    private final UUID orgId = UUID.randomUUID();
    private final UUID appId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private final UUID keyId = UUID.randomUUID();

    private IdentityBundle bundle() {
        return io.illg.gateway.identity.TestBundles.bundle(keyId, true, orgId, appId, userId,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, Map.of(), List.of());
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
}
