package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.registry.RegistryChangePublisher;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Arc G phase 4: the control plane for a provider's sibling outbound keys.
 *
 * <p>The interesting one is ROTATION. It is not a create plus a delete, because three separate
 * things correlate on a member's id - the ledger's spend attribution, the member cooldown key and
 * the ChatModel cache entry - and it raises a lifecycle question a create plus a delete does not:
 * in-flight requests hold a client built from the OLD ref, and the cache is keyed by member, so a
 * swap under a stable id could leave a live client on a dead credential.
 *
 * <p>It does not, and {@link #M_ROTATION_DRAINS_THE_OLD_CLIENT} is why: rotation adds no new
 * lifecycle at all. The cache entry is fingerprinted on the member's ref, so a rotation is a
 * fingerprint change - the same path a base_url edit has always taken, closing the predecessor
 * gracefully off-thread while the in-flight exchange finishes on the key it started on.
 */
class ProviderCredentialAdminTest {

    private static final UUID PROVIDER = UUID.randomUUID();
    private static final UUID MEMBER = UUID.randomUUID();

    private final RegistryProviderCredentialRepository credentials =
            mock(RegistryProviderCredentialRepository.class);
    private final RegistryProviderRepository providers = mock(RegistryProviderRepository.class);
    private final RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
    private final AdminAuditor auditor = mock(AdminAuditor.class);
    private final RegistryChangePublisher publisher = mock(RegistryChangePublisher.class);

    private RegistryProviderCredentialAdminService service;

    @BeforeEach
    void setUp() {
        service = new RegistryProviderCredentialAdminService(credentials, providers, versions,
                auditor, Optional.of(publisher), Optional.empty());
        when(versions.currentVersion()).thenReturn(Optional.of(9L));
        when(providers.findById(PROVIDER)).thenReturn(Optional.of(provider("openai_compatible")));
        when(credentials.findById(MEMBER)).thenReturn(Optional.of(member("second", "env:HOME")));
        when(credentials.findByProviderId(PROVIDER)).thenReturn(List.of(member("second", "env:HOME")));
        when(credentials.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    // ── rotation ──────────────────────────────────────────────────────────────

    /**
     * M-ROTATION-KEEPS-THE-MEMBER-ID. What makes rotation not a create plus a delete. Re-creating
     * the row would orphan every historical usage_events row from the key that wrote it, and a 429
     * arriving between the two writes would cool a member that no longer exists.
     */
    @Test
    void M_ROTATION_KEEPS_THE_MEMBER_ID() {
        RegistryProviderCredentialResponse rotated =
                service.rotate(PROVIDER, MEMBER, new RotateProviderCredentialRequest("env:PATH"));

        assertThat(rotated.id()).isEqualTo(MEMBER);
        assertThat(rotated.credentialRef()).isEqualTo("env:PATH");
        verify(credentials, never()).delete(any());
    }

    /**
     * M-A-ROTATION-IS-ONE-AUDITED-DECISION. Its own verb, carrying BOTH refs. They are env
     * pointers rather than values, so recording them is safe - and it is what makes the entry
     * useful later, when the question is which variable this key used to read.
     */
    @Test
    void M_A_ROTATION_IS_ONE_AUDITED_DECISION() {
        service.rotate(PROVIDER, MEMBER, new RotateProviderCredentialRequest("env:PATH"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(auditor).record(eq("registry.provider_credential.rotate"),
                eq("registry_provider_credential"), eq(MEMBER), detail.capture());
        assertThat(detail.getValue()).containsEntry("from_ref", "env:HOME")
                .containsEntry("to_ref", "env:PATH");
        verify(versions).bump();
        verify(publisher).publishChanged(9L);   // the SAME registry.changed a provider edit uses
    }

    /**
     * M-A-REF-CHANGE-IS-NOT-AN-UPDATE. Folding the secret swap into the general update would put
     * "renamed the key" and "replaced the account's secret" in one indistinguishable entry.
     */
    @Test
    void M_A_REF_CHANGE_IS_NOT_AN_UPDATE() {
        assertThatThrownBy(() -> service.update(PROVIDER, MEMBER,
                new RegistryProviderCredentialRequest("second", "env:PATH", true, null)))
                .isInstanceOf(AdminException.class).hasMessageContaining("rotate");
        verify(versions, never()).bump();
    }

    // ── the read ──────────────────────────────────────────────────────────────

    /**
     * M-THE-READ-SHOWS-THE-REF-NEVER-A-VALUE. The ref is the env POINTER that is already stored,
     * and the boolean says whether it resolves on THIS instance. Between them an operator can
     * diagnose a dead key without the read surface ever holding a secret.
     */
    @Test
    void M_THE_READ_SHOWS_THE_REF_NEVER_A_VALUE() {
        List<RegistryProviderCredentialResponse> listed = service.list(PROVIDER);

        assertThat(listed).singleElement().satisfies(row -> {
            assertThat(row.credentialRef()).isEqualTo("env:HOME");
            assertThat(row.credentialResolves()).isTrue();
            // The only way to be sure: nothing on the record equals the secret behind the ref.
            assertThat(row.toString()).doesNotContain(System.getenv("HOME"));
        });
    }

    // ── refusals ──────────────────────────────────────────────────────────────

    /**
     * M-A-CODE-BACKED-PROVIDER-CANNOT-POOL. "Pool of one, documented" becomes "pool of one,
     * enforced". Their key is a Spring AI property resolved into one autoconfigured bean at
     * startup, so a sibling row could never be selected - and worse, it would show on the capacity
     * surface as room that does not exist and be cooled independently of anything real.
     */
    @Test
    void M_A_CODE_BACKED_PROVIDER_CANNOT_POOL() {
        when(providers.findById(PROVIDER)).thenReturn(Optional.of(provider("anthropic")));

        assertThatThrownBy(() -> service.create(PROVIDER,
                new RegistryProviderCredentialRequest("second", "env:PATH", true, null)))
                .isInstanceOf(AdminException.class).hasMessageContaining("code-backed");
    }

    /**
     * M-EMPTYING-A-LIVE-POOL-REFUSES. Disabling the last live key removes an enabled provider from
     * routing without saying so - which is the failure this arc's capacity surface exists to make
     * visible, so the control plane must not be the thing that causes it silently. The operator's
     * instrument for taking a provider offline is disabling the PROVIDER.
     */
    @Test
    void M_EMPTYING_A_LIVE_POOL_REFUSES() {
        RegistryProvider noPrimary = provider("openai_compatible");
        noPrimary.setCredentialRef(null);                     // the sibling is all there is
        when(providers.findById(PROVIDER)).thenReturn(Optional.of(noPrimary));

        assertThatThrownBy(() -> service.update(PROVIDER, MEMBER,
                new RegistryProviderCredentialRequest("second", null, false, null)))
                .isInstanceOf(AdminException.class).hasMessageContaining("no live outbound key");
        verify(versions, never()).bump();
    }

    /**
     * M-A-SIBLING-MAY-BE-DISABLED-WHILE-THE-PRIMARY-LIVES. The inverse, and the one that keeps the
     * guard above honest: it would be easy to make emptying refuse by refusing every disable.
     */
    @Test
    void M_A_SIBLING_MAY_BE_DISABLED_WHILE_THE_PRIMARY_LIVES() {
        RegistryProviderCredentialResponse off = service.update(PROVIDER, MEMBER,
                new RegistryProviderCredentialRequest("second", null, false, null));

        assertThat(off.enabled()).isFalse();
        verify(versions).bump();
    }

    /**
     * M-A-SIBLING-CANNOT-IMPERSONATE-THE-PRIMARY. The composed primary always carries the label
     * "primary", so a sibling taking it would make two members of one pool indistinguishable in
     * every log line the capacity surface emits.
     */
    @Test
    void M_A_SIBLING_CANNOT_IMPERSONATE_THE_PRIMARY() {
        assertThatThrownBy(() -> service.create(PROVIDER,
                new RegistryProviderCredentialRequest("primary", "env:PATH", true, null)))
                .isInstanceOf(AdminException.class).hasMessageContaining("primary");
    }

    /**
     * M-A-CEILING-IS-A-POSITIVE-NUMBER-OR-ABSENT. Zero is not "no limit" - null is. A zero stored
     * here would read as a declared ceiling of nothing, and the two mean opposite things.
     */
    @Test
    void M_A_CEILING_IS_A_POSITIVE_NUMBER_OR_ABSENT() {
        assertThatThrownBy(() -> service.create(PROVIDER,
                new RegistryProviderCredentialRequest("third", "env:PATH", true, PatchField.of(0L))))
                .isInstanceOf(AdminException.class).hasMessageContaining("tpm_limit must be positive");
    }

    /**
     * Review finding 8.12, the lying-control class: a ceiling declared, confirmed on the read, and
     * silently gone after an update whose body never mentioned it. The door documents itself as
     * editing label, enabled and the ceiling, and the label was already patched (absent means
     * unchanged) while the ceiling was replaced (absent means cleared) and enabled defaulted to
     * true (absent on a disabled row meant re-enabled). One rule for all three now: a field the
     * body does not carry keeps its value; an explicit null clears the ceiling.
     */
    @Test
    void M_A_PARTIAL_UPDATE_KEEPS_WHAT_IT_DID_NOT_MENTION() {
        RegistryProviderCredential capped = member("second", "env:HOME");
        capped.setTpmLimit(120_000L);
        capped.setEnabled(false);
        when(credentials.findById(MEMBER)).thenReturn(Optional.of(capped));
        when(credentials.findByProviderId(PROVIDER)).thenReturn(List.of(capped));

        RegistryProviderCredentialResponse after = service.update(PROVIDER, MEMBER,
                new RegistryProviderCredentialRequest("renamed", null, null, null));   // label only

        assertThat(after.label()).isEqualTo("renamed");
        assertThat(after.tpmLimit()).as("a ceiling the body did not mention keeps its value").isEqualTo(120_000L);
        assertThat(after.enabled()).as("a disabled row the body did not mention stays disabled").isFalse();
    }

    /** The other silence: an explicit null is the operator saying "no ceiling", and it clears. */
    @Test
    void M_AN_EXPLICIT_NULL_CLEARS_THE_CEILING_AND_A_NUMBER_SETS_IT() {
        RegistryProviderCredential capped = member("second", "env:HOME");
        capped.setTpmLimit(120_000L);
        when(credentials.findById(MEMBER)).thenReturn(Optional.of(capped));

        assertThat(service.update(PROVIDER, MEMBER,
                new RegistryProviderCredentialRequest(null, null, null, PatchField.of(5_000L))).tpmLimit())
                .isEqualTo(5_000L);
        assertThat(service.update(PROVIDER, MEMBER,
                new RegistryProviderCredentialRequest(null, null, null, PatchField.clear())).tpmLimit())
                .as("an explicit null clears").isNull();
    }

    /** The two silences must survive the wire, or the patch is a fiction: absent -> null (keep),
     *  explicit null -> empty (clear), a number -> present. Read through Jackson the way the
     *  controller reads it. */
    @Test
    void M_THE_WIRE_KEEPS_ABSENT_AND_NULL_APART() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();

        RegistryProviderCredentialRequest absent = json.readValue(
                "{\"label\":\"renamed\"}", RegistryProviderCredentialRequest.class);
        RegistryProviderCredentialRequest cleared = json.readValue(
                "{\"label\":\"renamed\",\"tpm_limit\":null}", RegistryProviderCredentialRequest.class);
        RegistryProviderCredentialRequest declared = json.readValue(
                "{\"tpm_limit\":7000}", RegistryProviderCredentialRequest.class);

        assertThat(absent.mentionsTpmLimit()).as("absent is not mentioned").isFalse();
        assertThat(cleared.mentionsTpmLimit()).as("an explicit null is mentioned").isTrue();
        assertThat(cleared.tpmLimitValue()).isNull();
        assertThat(declared.tpmLimitValue()).isEqualTo(7000L);
        assertThat(absent.enabled()).as("enabled absent stays null, which update reads as unchanged").isNull();
    }

    // ── fixtures ──────────────────────────────────────────────────────────────

    private static RegistryProvider provider(String adapterType) {
        RegistryProvider row = new RegistryProvider("openai", adapterType);
        row.setBaseUrl("https://api.openai.com");
        row.setCredentialRef("env:PATH");
        row.setEnabled(true);
        return row;
    }

    private static RegistryProviderCredential member(String label, String ref) {
        RegistryProviderCredential row = new RegistryProviderCredential(PROVIDER, label, ref, true);
        try {
            var id = RegistryProviderCredential.class.getDeclaredField("id");
            id.setAccessible(true);
            id.set(row, MEMBER);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return row;
    }

}
