package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.registry.RegistryChangePublisher;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The control plane for a provider's SIBLING outbound keys (Arc G phase 4): create, rotate,
 * disable, delete. The primary keeps its own door on {@link RegistryProviderAdminService}, because
 * it lives on the providers row and always has.
 *
 * <p>Same mutation pipeline as every other registry plane - <b>validate, write and bump
 * {@code registry_version} in one transaction, audit, then publish on the shared
 * {@code registry.changed} channel after commit</b> - because a pool change invalidates the same
 * snapshot a provider change does. Every instance reloads, and its ChatModel-cache sweep closes
 * whatever the change orphaned.
 *
 * <h2>Rotation DRAINS. It does not cut, and it is not a create plus a delete</h2>
 * A rotation replaces the {@code env:NAME} behind an existing member, keeping the row and its id.
 * That is the whole point: three separate things correlate on that id - the ledger's
 * {@code usage_events.provider_credential_id}, the member cooldown key, and the ChatModel cache
 * key - so re-creating the row would orphan every historical usage row from the key that wrote it,
 * and a 429 arriving between the delete and the create would cool a member that no longer exists.
 *
 * <p>The concern that makes rotation interesting is real: in-flight requests hold a client built
 * from the OLD ref, and the cache is keyed by member, so a naive swap would leave a live client on
 * a dead credential. It does not, and the reason is that rotation adds no new lifecycle. The cache
 * entry is stamped with a fingerprint that includes the member's ref, so a rotation is simply a
 * fingerprint change - the same path a {@code base_url} or {@code timeout_ms} edit has always
 * taken. The next call builds a fresh entry under the same key and the old entry is closed
 * GRACEFULLY, off-thread: JDK 21's {@code HttpClient.close()} waits for in-flight exchanges, and
 * the netty {@code ConnectionProvider} releases connections as they return. The request that was
 * mid-flight when the operator rotated finishes on the key it started on, which is the only
 * correct answer - the provider has already accepted it under that key.
 *
 * <p><b>A rotation does not clear the member's cooldown.</b> The cooldown is a five-second window,
 * not durable state, so it costs nothing to wait out - and clearing it would hand an operator a
 * way to paper over a real 429 by rotating, which is the one thing a capacity signal must not
 * offer.
 *
 * <h2>Refusals</h2>
 * Only {@code openai_compatible} providers can hold sibling keys. The three code-backed vendors
 * resolve their key from a Spring AI property into one autoconfigured bean at startup, so a
 * sibling row on one of them is config that can never be selected - worse, it would show on the
 * capacity surface as room that does not exist, and would be cooled independently of anything
 * real. "Pool of one, documented" becomes "pool of one, enforced".
 *
 * <p>And a change that would leave an ENABLED provider with no live member is refused, because
 * that silently removes the provider from routing. The operator's instrument for taking a provider
 * offline is disabling the PROVIDER, where the intent is legible - the same shape as the existing
 * refusal to delete a code-backed provider ("disable it instead").
 */
@Service
public class RegistryProviderCredentialAdminService {

    /** The same grammar the primary's ref is held to. Pools must not weaken it. */
    private static final Pattern ENV_REF = Pattern.compile("^env:[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern LABEL = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    /** The composed primary's reserved label, so a sibling cannot impersonate it. */
    private static final String PRIMARY_LABEL =
            dev.pointsman.gateway.registry.RegistrySnapshot.ProviderCredential.PRIMARY_LABEL;

    private final RegistryProviderCredentialRepository credentials;
    private final RegistryProviderRepository providers;
    private final RegistryVersionRepository versions;
    private final AdminAuditor auditor;
    private final Optional<RegistryChangePublisher> publisher;
    private final Optional<dev.pointsman.gateway.registry.ModelRegistry> registry;

    public RegistryProviderCredentialAdminService(
            RegistryProviderCredentialRepository credentials,
            RegistryProviderRepository providers,
            RegistryVersionRepository versions,
            AdminAuditor auditor,
            Optional<RegistryChangePublisher> publisher,
            Optional<dev.pointsman.gateway.registry.ModelRegistry> registry) {
        this.credentials = credentials;
        this.providers = providers;
        this.versions = versions;
        this.auditor = auditor;
        this.publisher = publisher;
        this.registry = registry;
    }

    // ── read ──────────────────────────────────────────────────────────────────

    /**
     * The provider's sibling keys. The PRIMARY is not listed here: it lives on the providers row
     * and {@code GET /admin/registry/providers} already returns it, with the same ref-plus-boolean
     * contract. Listing it twice would be the second copy of the same fact that phase 1 refused.
     */
    @Transactional(readOnly = true)
    public List<RegistryProviderCredentialResponse> list(UUID providerId) {
        requireProvider(providerId);
        return credentials.findByProviderId(providerId).stream()
                .sorted(java.util.Comparator.comparing(RegistryProviderCredential::getLabel))
                .map(RegistryProviderCredentialResponse::of)
                .toList();
    }

    // ── write ─────────────────────────────────────────────────────────────────

    @Transactional
    public RegistryProviderCredentialResponse create(UUID providerId,
                                                     RegistryProviderCredentialRequest req) {
        RegistryProvider provider = requirePoolable(providerId);
        validateLabel(req.label());
        validateRef(req.credentialRef());
        validateLimit(req.tpmLimitValue());
        if (PRIMARY_LABEL.equals(req.label())) {
            throw AdminException.badRequest("'" + PRIMARY_LABEL + "' is the label "
                    + "the composed primary always carries - a sibling using it would make two "
                    + "members of one pool indistinguishable in every log line");
        }
        if (credentials.findByProviderId(providerId).stream()
                .anyMatch(c -> c.getLabel().equals(req.label()))) {
            throw AdminException.conflict("provider '" + provider.getName()
                    + "' already has a credential labelled '" + req.label() + "'");
        }
        RegistryProviderCredential row = new RegistryProviderCredential(providerId, req.label(),
                req.credentialRef(), req.enabled() == null || req.enabled(), req.tpmLimitValue());
        credentials.save(row);
        return mutated(provider, row, "registry.provider_credential.create",
                Map.of("label", row.getLabel()));
    }

    /**
     * Label, enabled and the ceiling, as a PATCH: a field the body does not carry keeps the row's
     * value (review finding 8.12 - the ceiling used to be replaced by absence, and enabled used to
     * default to true, so a body that mentioned neither erased a declared ceiling and re-enabled a
     * disabled key, both silently). An explicit {@code "tpm_limit": null} clears the ceiling.
     * NOT the ref - see {@link #rotate}, which exists so that swapping a live secret is a decision
     * with its own name in the audit log.
     */
    @Transactional
    public RegistryProviderCredentialResponse update(UUID providerId, UUID id,
                                                     RegistryProviderCredentialRequest req) {
        RegistryProvider provider = requirePoolable(providerId);
        RegistryProviderCredential row = requireMember(providerId, id);
        if (req.credentialRef() != null && !req.credentialRef().equals(row.getCredentialRef())) {
            throw AdminException.badRequest("credential_ref is not updatable here - POST "
                    + "/{id}/rotate replaces the secret behind this key, so that a rotation is one "
                    + "audited decision rather than an incidental field change");
        }
        if (req.label() != null && !req.label().equals(row.getLabel())) {
            validateLabel(req.label());
            row.setLabel(req.label());
        }
        if (req.mentionsTpmLimit()) {
            validateLimit(req.tpmLimitValue());
            row.setTpmLimit(req.tpmLimitValue());   // a number sets, an explicit null clears
        }
        boolean enabled = req.enabled() == null ? row.isEnabled() : req.enabled();
        if (!enabled && row.isEnabled()) {
            refuseIfItEmptiesThePool(provider, id);
        }
        row.setEnabled(enabled);
        row.touch();
        credentials.save(row);
        return mutated(provider, row, "registry.provider_credential.update",
                Map.of("label", row.getLabel(), "enabled", row.isEnabled()));
    }

    /**
     * Replace the secret behind this key, keeping its identity. See the class javadoc for why that
     * is not a create plus a delete and why the old client drains rather than being cut.
     */
    @Transactional
    public RegistryProviderCredentialResponse rotate(UUID providerId, UUID id,
                                                     RotateProviderCredentialRequest req) {
        RegistryProvider provider = requirePoolable(providerId);
        RegistryProviderCredential row = requireMember(providerId, id);
        validateRef(req.credentialRef());
        if (req.credentialRef().equals(row.getCredentialRef())) {
            throw AdminException.badRequest("credential_ref is already '" + req.credentialRef()
                    + "' - a rotation to the same reference changes nothing and would record an "
                    + "audit entry claiming a secret was replaced");
        }
        // A rotation onto a reference this instance cannot resolve takes the key out of the pool.
        // That is allowed while a sibling can carry the traffic (a rolling deploy sets the variable
        // instance by instance, and the .live/.total gauges report the gap), but not when it is the
        // last one standing.
        if (!RegistryProviderResponse.credentialResolves(req.credentialRef())) {
            refuseIfItEmptiesThePool(provider, id);
        }
        String previous = row.getCredentialRef();
        row.setCredentialRef(req.credentialRef());
        row.touch();
        credentials.save(row);
        return mutated(provider, row, "registry.provider_credential.rotate",
                // The refs are env POINTERS, never values, so both are safe to record - and both
                // are what makes the entry useful: an operator reading it later needs to know which
                // variable this key used to read.
                Map.of("label", row.getLabel(), "from_ref", previous,
                        "to_ref", row.getCredentialRef()));
    }

    @Transactional
    public void delete(UUID providerId, UUID id) {
        RegistryProvider provider = requirePoolable(providerId);
        RegistryProviderCredential row = requireMember(providerId, id);
        refuseIfItEmptiesThePool(provider, id);
        credentials.delete(row);
        mutated(provider, row, "registry.provider_credential.delete",
                Map.of("label", row.getLabel()));
    }

    // ── guards ────────────────────────────────────────────────────────────────

    private RegistryProvider requireProvider(UUID providerId) {
        return providers.findById(providerId)
                .orElseThrow(() -> AdminException.notFound("no provider " + providerId));
    }

    private RegistryProvider requirePoolable(UUID providerId) {
        RegistryProvider provider = requireProvider(providerId);
        if (!"openai_compatible".equals(provider.getAdapterType())) {
            throw AdminException.badRequest("provider '" + provider.getName() + "' is code-backed ("
                    + provider.getAdapterType() + ") and cannot hold a pool - its key is resolved "
                    + "from a Spring AI property into one autoconfigured bean at startup, so a "
                    + "second row here could never be selected and would report capacity that does "
                    + "not exist");
        }
        return provider;
    }

    private RegistryProviderCredential requireMember(UUID providerId, UUID id) {
        RegistryProviderCredential row = credentials.findById(id)
                .orElseThrow(() -> AdminException.notFound("no provider credential " + id));
        if (!providerId.equals(row.getProviderId())) {
            // Addressed under the wrong provider: a 404 rather than a silent cross-provider write.
            throw AdminException.notFound("provider credential " + id
                    + " does not belong to provider " + providerId);
        }
        return row;
    }

    /**
     * Refuses a change that would leave an ENABLED provider with nothing live to route through.
     * Silently removing a provider from routing is the failure this arc's capacity surface exists
     * to make visible, so the control plane must not be the thing that causes it.
     */
    private void refuseIfItEmptiesThePool(RegistryProvider provider, UUID losing) {
        if (!provider.isEnabled()) {
            return;   // already offline: there is no routing to remove it from
        }
        boolean primaryLive = provider.getCredentialRef() != null
                && !provider.getCredentialRef().isBlank()
                && RegistryProviderResponse.credentialResolves(provider.getCredentialRef());
        boolean siblingLive = credentials.findByProviderId(provider.getId()).stream()
                .filter(c -> !c.getId().equals(losing))
                .anyMatch(c -> c.isEnabled()
                        && RegistryProviderResponse.credentialResolves(c.getCredentialRef()));
        if (!primaryLive && !siblingLive) {
            throw AdminException.conflict("that would leave enabled provider '" + provider.getName()
                    + "' with no live outbound key, which removes it from routing without saying "
                    + "so - disable the PROVIDER instead, where the intent is legible");
        }
    }

    private static void validateLabel(String label) {
        if (label == null || !LABEL.matcher(label).matches()) {
            throw AdminException.badRequest("malformed credential label '" + label
                    + "' - lowercase letters/digits then [a-z0-9_-], max 64 chars");
        }
    }

    private static void validateRef(String ref) {
        if (ref == null || !ENV_REF.matcher(ref).matches()) {
            throw AdminException.badRequest("credential_ref must be an env reference (env:NAME) - "
                    + "secrets are never stored; got '" + ref + "'");
        }
    }

    private static void validateLimit(Long tpmLimit) {
        if (tpmLimit != null && tpmLimit <= 0) {
            throw AdminException.badRequest("tpm_limit must be positive, or omitted for no declared "
                    + "ceiling (which is infinite headroom); got " + tpmLimit);
        }
    }

    // ── the shared mutation tail ──────────────────────────────────────────────

    /** Bump and audit in the same transaction, then reload locally and publish after commit -
     *  verbatim the tail {@link RegistryProviderAdminService} uses, on the SAME channel, because a
     *  pool change invalidates exactly the snapshot a provider change does. The unconditional local
     *  reload is what makes the write visible with Redis off, where there is no pub/sub loop-back. */
    private RegistryProviderCredentialResponse mutated(RegistryProvider provider,
                                                       RegistryProviderCredential row,
                                                       String action, Map<String, Object> extra) {
        versions.bump();
        long version = versions.currentVersion().orElse(0L);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("provider", provider.getName());
        detail.putAll(extra);
        detail.put("registry_version", version);
        auditor.record(action, "registry_provider_credential", row.getId(), detail);
        reloadLocalAfterCommit();
        publisher.ifPresent(p -> p.publishChanged(version));
        return RegistryProviderCredentialResponse.of(row);
    }

    private void reloadLocalAfterCommit() {
        if (registry.isEmpty()) {
            return;
        }
        Runnable reload = () -> registry.get().reload();
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    reload.run();
                                }
                            });
        } else {
            reload.run();
        }
    }
}
