package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.proxy.ProviderProbe;
import dev.pointsman.gateway.registry.RegistryChangePublisher;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The provider control plane's contract: write-time refusal of everything the adapter would refuse
 * at build time, the same mutation tail as the models plane (bump → audit → publish on the SAME
 * channel), structural immutability (name/adapter_type), RESTRICT-backed delete, and the advisory
 * probe (force-enable never consults it).
 */
class RegistryProviderAdminServiceTest {

    private final RegistryProviderRepository providers = mock(RegistryProviderRepository.class);
    private final RegistryModelRepository models = mock(RegistryModelRepository.class);
    private final RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
    private final AdminAuditor auditor = mock(AdminAuditor.class);
    private final RegistryChangePublisher publisher = mock(RegistryChangePublisher.class);
    private final ProviderProbe probe = mock(ProviderProbe.class);

    private RegistryProviderAdminService service;

    @BeforeEach
    void setUp() {
        service = new RegistryProviderAdminService(providers, models, versions, auditor,
                Optional.of(publisher), Optional.empty(), probe);
        when(versions.currentVersion()).thenReturn(Optional.of(7L));
        when(providers.findByName(anyString())).thenReturn(Optional.empty());
        when(models.findAll()).thenReturn(List.of());
    }

    // ── The mutation tail: bump → audit → after-commit publish, same channel ──

    @Test
    void aCreateBumpsAuditsAndPublishesOnTheSharedChannel() {
        RegistryProviderResponse created = service.create(validRequest("acme-ai"));

        assertThat(created.name()).isEqualTo("acme-ai");
        verify(versions).bump();
        verify(auditor).record(eq("registry.provider.create"), eq("registry_provider"), any(), any());
        verify(publisher).publishChanged(7L);          // the SAME registry.changed the models use
    }

    @Test
    void aDuplicateNameConflicts() {
        when(providers.findByName("acme-ai")).thenReturn(Optional.of(new RegistryProvider("acme-ai",
                "openai_compatible")));
        assertThatThrownBy(() -> service.create(validRequest("acme-ai")))
                .isInstanceOf(AdminException.class).hasMessageContaining("already exists");
        verify(versions, never()).bump();
    }

    // ── Write-time refusal (what the adapter would refuse at build) ───────────

    @Test
    void writeTimeValidationRefusesWhatTheAdapterWouldRefuse() {
        // Unknown adapter type — the escalation ladder has four rungs, not five.
        assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "grpc_custom",
                "https://x", "env:K", Map.of(), Map.of(), 1000, false)))
                .isInstanceOf(AdminException.class).hasMessageContaining("unknown adapter_type");

        // openai_compatible without a base_url is unroutable.
        assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "openai_compatible",
                null, "env:K", Map.of(), Map.of(), 1000, false)))
                .isInstanceOf(AdminException.class).hasMessageContaining("base_url");

        // Secrets never land in rows: only env: references.
        assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "openai_compatible",
                "https://x", "sk-live-SECRET", Map.of(), Map.of(), 1000, false)))
                .isInstanceOf(AdminException.class).hasMessageContaining("env:NAME");

        // Unknown quirk KEY refused at write — the same closed set the adapter enforces at build.
        assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "openai_compatible",
                "https://x", "env:K", Map.of("maxTokenField", "max_tokens"), Map.of(), 1000, false)))
                .isInstanceOf(AdminException.class).hasMessageContaining("unknown quirk");

        // Unknown quirk VALUE too.
        assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "openai_compatible",
                "https://x", "env:K", Map.of("systemRole", "sytem"), Map.of(), 1000, false)))
                .isInstanceOf(AdminException.class).hasMessageContaining("unknown value");

        // The gateway owns Authorization — extra_headers must not fight it.
        assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "openai_compatible",
                "https://x", "env:K", Map.of(), Map.of("Authorization", "Bearer nope"), 1000, false)))
                .isInstanceOf(AdminException.class).hasMessageContaining("Authorization");

        verify(versions, never()).bump();              // nothing invalid ever bumps
    }

    // ── Credential-shaped headers: secret hygiene, a DIFFERENT ruling than RESERVED ──
    // RESERVED_HEADERS is collision avoidance (the gateway owns the header); this set is
    // secret hygiene (a value under the name IS a secret, and secrets never rest in the
    // registry — credential_ref carries an env POINTER instead). Two lists, two reasons,
    // two messages. Named mutation M-CRED-SHAPED-PASSES: drop the clause → these redden.

    @Test
    void credentialShapedHeadersAreRefusedWithTheirOwnReason() {
        // x-api-key is Anthropic's own credential header — case-insensitive, like RESERVED.
        assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "openai_compatible",
                "https://x", "env:K", Map.of(), Map.of("X-Api-Key", "sk-ant-nope"), 1000, false)))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("credential-shaped")
                .hasMessageContaining("credential_ref");

        // api-key (Azure OpenAI) — and the message is the hygiene one, NOT the collision one.
        assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "openai_compatible",
                "https://x", "env:K", Map.of(), Map.of("api-key", "azure-nope"), 1000, false)))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("credential-shaped")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("the gateway owns it"));

        verify(versions, never()).bump();              // nothing invalid ever bumps
    }

    /** Phase B3: the gateway sends X-Pointsman-Dispatch-Id on every provider request; a row must not set it. */
    @Test
    void theDispatchHeaderIsReservedCaseInsensitively() {
        for (String name : List.of("X-Pointsman-Dispatch-Id", "x-pointsman-dispatch-id")) {
            assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "openai_compatible",
                    "https://x", "env:K", Map.of(), Map.of(name, "spoof"), 1000, false)))
                    .isInstanceOf(AdminException.class)
                    .hasMessageContaining(name)
                    .hasMessageContaining("the gateway owns it")
                    .hasMessageContaining("physical provider send");
        }
        verify(versions, never()).bump();              // nothing invalid ever bumps
    }

    @Test
    void theRefusalJudgesTheSubmittedMapNeverTheStoredRow() {
        // Full-replacement semantics: a write that does not resubmit the offending header is
        // not blocked by the row's stored contents (here: null clears — an unrelated edit on a
        // legacy row sails through and drops the header with it).
        UUID id = UUID.randomUUID();
        RegistryProvider row = new RegistryProvider("acme-ai", "openai_compatible");
        row.setExtraHeaders(Map.of("x-api-key", "legacy-row-value"));   // seeded PAST the door
        when(providers.findById(id)).thenReturn(Optional.of(row));

        RegistryProviderResponse updated = service.update(id, new RegistryProviderRequest(
                "acme-ai", "openai_compatible", "https://x", "env:K", Map.of(), null, 2000, true));
        assertThat(updated.extraHeaders()).isEmpty();

        // …but a submitted map that still carries it is refused, whatever the row held before.
        assertThatThrownBy(() -> service.update(id, new RegistryProviderRequest(
                "acme-ai", "openai_compatible", "https://x", "env:K", Map.of(),
                Map.of("x-api-key", "legacy-row-value"), 2000, true)))
                .isInstanceOf(AdminException.class).hasMessageContaining("credential-shaped");
    }

    @Test
    void redactionSentinelsAreRefusedOnTheWayBackIn() {
        // Exports redact header values to a sentinel; importing/writing the sentinel as a real
        // value would silently corrupt the row. Named mutation M-SENTINEL-REIMPORTED: drop the
        // guard → this reddens.
        assertThatThrownBy(() -> service.create(new RegistryProviderRequest("v", "openai_compatible",
                "https://x", "env:K", Map.of(),
                Map.of("x-custom", "[redacted sha256/abcdef123456]"), 1000, false)))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("redact")
                .hasMessageContaining("re-enter");
    }

    // ── The audit surface: admin_audit_events is retained INDEFINITELY — header values
    //    must never reach it. This was already true (detail = provider/adapter_type/enabled/
    //    version); the pin makes it enforced rather than accidental. ──────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void auditDetailNeverCarriesExtraHeaderValues() {
        RegistryProviderResponse created = service.create(new RegistryProviderRequest(
                "acme-ai", "openai_compatible", "https://x", "env:K", Map.of(),
                Map.of("x-custom-tag", "wire-value-77"), 1000, false));
        assertThat(created.extraHeaders()).containsEntry("x-custom-tag", "wire-value-77");

        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(auditor).record(eq("registry.provider.create"), eq("registry_provider"), any(),
                detail.capture());
        assertThat(detail.getValue().toString())
                .as("the indefinitely-retained audit table never sees a header value")
                .doesNotContain("wire-value-77");
    }

    // ── Structural immutability ───────────────────────────────────────────────

    @Test
    void nameAndAdapterTypeAreImmutableOnUpdate() {
        RegistryProvider row = new RegistryProvider("acme-ai", "openai_compatible");
        UUID id = UUID.randomUUID();
        when(providers.findById(id)).thenReturn(Optional.of(row));

        assertThatThrownBy(() -> service.update(id, validRequest("renamed-ai")))
                .isInstanceOf(AdminException.class).hasMessageContaining("immutable");
        assertThatThrownBy(() -> service.update(id, new RegistryProviderRequest("acme-ai", "openai",
                "https://x", "env:K", Map.of(), Map.of(), 1000, true)))
                .isInstanceOf(AdminException.class).hasMessageContaining("adapter_type is immutable");
    }

    // ── Delete: RESTRICT-backed, code rows protected ──────────────────────────

    @Test
    void deleteRefusesCodeBackedRowsAndSurfacesTheRestrictFkAsConflict() {
        UUID codeId = UUID.randomUUID();
        when(providers.findById(codeId)).thenReturn(Optional.of(new RegistryProvider("openai", "openai")));
        assertThatThrownBy(() -> service.delete(codeId))
                .isInstanceOf(AdminException.class).hasMessageContaining("code-backed");

        UUID boundId = UUID.randomUUID();
        RegistryProvider bound = new RegistryProvider("acme-ai", "openai_compatible");
        when(providers.findById(boundId)).thenReturn(Optional.of(bound));
        doThrow(new DataIntegrityViolationException("fk_models_provider"))
                .when(providers).delete(bound);
        assertThatThrownBy(() -> service.delete(boundId))
                .isInstanceOf(AdminException.class).hasMessageContaining("bound models");
    }

    // ── Probe: advisory; force-enable never consults it ──────────────────────

    @Test
    void probeRecordsTheOutcomeOnTheRowWithoutBumpingTheRegistry() {
        UUID id = UUID.randomUUID();
        RegistryProvider row = new RegistryProvider("acme-ai", "openai_compatible");
        row.setBaseUrl("https://api.acme.example");
        row.setCredentialRef("env:HOME");
        when(providers.findById(id)).thenReturn(Optional.of(row));
        when(probe.probe(any(), eq("acme-large"))).thenReturn(null);   // healthy

        RegistryProviderResponse ok = service.probe(id, "acme-large");
        assertThat(ok.probeStatus()).isEqualTo("ok");
        assertThat(ok.probeAt()).isNotNull();

        when(probe.probe(any(), eq("acme-large"))).thenReturn("UpstreamAuthException: 401");
        RegistryProviderResponse failed = service.probe(id, "acme-large");
        assertThat(failed.probeStatus()).startsWith("failed: UpstreamAuthException");

        verify(versions, never()).bump();              // probe is telemetry, not snapshot data
        verify(publisher, never()).publishChanged(org.mockito.ArgumentMatchers.anyLong());
        ArgumentCaptor<String> action = ArgumentCaptor.forClass(String.class);
        verify(auditor, org.mockito.Mockito.times(2)).record(action.capture(), eq("registry_provider"),
                any(), any());
        assertThat(action.getAllValues()).containsOnly("registry.provider.probe");
    }

    @Test
    void probeWithoutABoundModelDemandsOneAndForceEnableIgnoresProbeStatus() {
        UUID id = UUID.randomUUID();
        RegistryProvider row = new RegistryProvider("acme-ai", "openai_compatible");
        row.setBaseUrl("https://api.acme.example");
        row.setCredentialRef("env:HOME");
        row.setProbeStatus("failed: ConnectException: refused");       // a previously failed probe
        when(providers.findById(id)).thenReturn(Optional.of(row));

        assertThatThrownBy(() -> service.probe(id, null))
                .isInstanceOf(AdminException.class).hasMessageContaining("no enabled bound model");

        // FORCE-ENABLE: enabling is just enabling — the failed probe does not gate it.
        RegistryProviderResponse enabled = service.update(id, new RegistryProviderRequest(
                "acme-ai", "openai_compatible", "https://api.acme.example", "env:HOME",
                Map.of(), Map.of(), 30_000, true));
        assertThat(enabled.enabled()).isTrue();
        assertThat(enabled.probeStatus()).startsWith("failed:");       // status preserved, not consulted
        verify(publisher).publishChanged(7L);                          // the enable DID publish
    }

    private static RegistryProviderRequest validRequest(String name) {
        return new RegistryProviderRequest(name, "openai_compatible",
                "https://api.acme.example/v1", "env:ACME_API_KEY",
                Map.of("maxTokensField", "max_completion_tokens"), Map.of(), 30_000, false);
    }
}
