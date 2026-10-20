package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.AdminException;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * {@code /admin/observe/**} — the read-only observe plane, P4a: request truth from Postgres.
 *
 * <p><b>Naming honesty:</b> operators think in "requests", so the path says requests — the
 * SOURCE is the usage LEDGER ({@code usage_events}): ONE row per client data-plane request,
 * FINAL status (Phase A widened it — successes AND terminal failures, with error_type and
 * latency). Physical sends are available from the correlated dispatch endpoint; richer routing and guardrail spans stay in traces. The one
 * remaining boundary: PRE-IDENTITY failures (401s, bad keys) have no org to attribute to and
 * live in metrics/logs only.
 *
 * <p><b>Tenant scoping</b> mirrors {@code GET /admin/usage} exactly: ADMIN reads any org;
 * TENANT_ADMIN and VIEWER are locked to their own org (403 on a foreign {@code ?org=} — the
 * path-scoped contract). The detail endpoint is id-probed, so it follows the OTHER contract:
 * a foreign row is a 404 byte-identical to a missing one (never a 403 oracle).
 */
@RestController
@RequestMapping("/admin/observe")
public class ObserveController {

    static final int MAX_PAGE_SIZE = 100;
    static final int DEFAULT_PAGE_SIZE = 25;

    private final UsageEventRepository usageEvents;
    private final ControlPlaneAuthz authz;
    private final dev.pointsman.gateway.tenancy.ProviderDispatchRepository dispatches;
    /** Per-attempt rows exist only when the durable usage journal is on (the v1 profile); the quickstart has none. */
    private final boolean attemptRecording;

    public ObserveController(UsageEventRepository usageEvents, ControlPlaneAuthz authz,
                             dev.pointsman.gateway.tenancy.ProviderDispatchRepository dispatches,
                             dev.pointsman.gateway.tenancy.UsageJournal journal) {
        this.usageEvents = usageEvents;
        this.authz = authz;
        this.dispatches = dispatches;
        this.attemptRecording = journal.enabled();
    }

    /**
     * One org's requests, newest first. Optional filters ride the
     * {@code (org_id, created_at)} index: {@code from}/{@code to} (ISO-8601 instants,
     * half-open [from, to)), {@code model} (exact id), {@code cache_hit}, and {@code outcome}
     * ({@code success} = status &lt; 400, {@code failure} = status &gt;= 400).
     */
    @GetMapping("/requests")
    public RequestPageResponse listRequests(
            @RequestParam UUID org,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) String model,
            @RequestParam(name = "cache_hit", required = false) Boolean cacheHit,
            @RequestParam(required = false) String outcome,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + DEFAULT_PAGE_SIZE) int size) {
        authz.requireAtLeast("observe.requests", TargetKind.ORG, org,
                dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldOwnOrgRule(org, Role.TENANT_ADMIN, Role.VIEWER));
        int boundedPage = Math.max(0, page);
        int boundedSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        // sentinel time bounds: the query's range is unconditional (see pageForOrg's note)
        Instant fromBound = from == null ? Instant.EPOCH : from;
        Instant toBound = to == null ? Instant.parse("9999-01-01T00:00:00Z") : to;
        // outcome → sentinel status bounds (Phase A: failures live in the ledger now):
        // success = status < 400, failure = status >= 400, absent = everything.
        int minStatus = "failure".equalsIgnoreCase(outcome) ? 400 : 0;
        int maxStatus = "success".equalsIgnoreCase(outcome) ? 400 : 1000;
        Page<UsageEvent> result = usageEvents.pageForOrg(org, fromBound, toBound,
                minStatus, maxStatus,
                model == null || model.isBlank() ? null : model.trim(), cacheHit,
                PageRequest.of(boundedPage, boundedSize));
        return new RequestPageResponse(
                result.getContent().stream().map(RequestLedgerEntry::from).toList(),
                boundedPage, boundedSize, result.getTotalElements(), result.getTotalPages());
    }

    /**
     * One served request's ledger row. Id-probed: a row belonging to another org is a 404
     * byte-identical to a nonexistent id (anti-probing, the P1a contract).
     */
    @GetMapping("/requests/{id}")
    public RequestLedgerEntry getRequest(@PathVariable long id) {
        UsageEvent event = findEvent(id);
        // The seam call stays IN the handler: AuthzSeamRuleTest recognises a ControlPlaneAuthz call only
        // from the handler itself, never through a helper (its ruled narrowness).
        authz.requireAtLeastOrNotFound("observe.request", targetKind(event), event.getOrgId(), requiredRole(event),
                oldRule(event), "unknown request " + id);
        return RequestLedgerEntry.from(event);
    }

    /** The not-found half of anti-probing: requireAtLeastOrNotFound answers the same 404 for a row the caller
     *  may not see. */
    private UsageEvent findEvent(long id) {
        return usageEvents.findById(id)
                .orElseThrow(() -> AdminException.notFound("unknown request " + id));
    }

    private static TargetKind targetKind(UsageEvent event) {
        return event.getOrgId() == null ? TargetKind.ROOT : TargetKind.ORG;
    }

    private static dev.pointsman.gateway.core.grant.Role requiredRole(UsageEvent event) {
        return event.getOrgId() == null ? dev.pointsman.gateway.core.grant.Role.ADMIN
                : dev.pointsman.gateway.core.grant.Role.VIEWER;   // the ruled null-org degradation
    }

    private boolean oldRule(UsageEvent event) {
        return authz.oldAnyRoleRule(Role.ADMIN, Role.TENANT_ADMIN, Role.VIEWER)
                && authz.oldOrgVisibilityRule(event.getOrgId());
    }


    /** Read physical attempts only after the same anti-probing authorization as the ledger detail. */
    @GetMapping("/requests/{id}/dispatches")
    public DispatchPage getDispatches(@PathVariable long id,
                                      @RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "25") int size) {
        UsageEvent event = findEvent(id);
        authz.requireAtLeastOrNotFound("observe.request", targetKind(event), event.getOrgId(), requiredRole(event),
                oldRule(event), "unknown request " + id);
        int boundedPage = Math.max(0, page);
        if (event.getRequestId() == null) return new DispatchPage(null, false, attemptRecording, List.of(), boundedPage, false);
        var result = dispatches.findByRequestIdAndOrgIdOrderBySequenceNo(event.getRequestId(), event.getOrgId(),
                PageRequest.of(boundedPage, Math.min(MAX_PAGE_SIZE, Math.max(1, size))));
        return new DispatchPage(event.getRequestId(), true, attemptRecording, result.getContent().stream().map(DispatchEntry::from).toList(),
                boundedPage, result.hasNext());
    }

    public record DispatchPage(@JsonProperty("request_id") UUID requestId,
                               @JsonProperty("correlation_available") boolean correlationAvailable,
                               /* false = this gateway records no provider attempts (no durable journal), so an
                                  empty page says nothing about whether a send occurred */
                               @JsonProperty("recording_enabled") boolean recordingEnabled,
                               List<DispatchEntry> items, int page, @JsonProperty("has_next") boolean hasNext) { }

    /** No credential identifiers or secrets are exposed. Unknown usage stays null. */
    public record DispatchEntry(@JsonProperty("dispatch_id") UUID dispatchId, int sequence,
                                int rung, int attempt, String provider, String model, String outcome,
                                @JsonProperty("http_status") Integer httpStatus,
                                @JsonProperty("error_class") String errorClass,
                                @JsonProperty("cost_usd") BigDecimal costUsd,
                                @JsonProperty("usage_provenance") String usageProvenance,
                                @JsonProperty("dispatched_at") Instant dispatchedAt,
                                @JsonProperty("finished_at") Instant finishedAt,
                                /** V68 (PF-AO-1): the identity the provider reported for this send, sanitized; null when
                                 *  it named none. {@code model} is the dispatched deployment's id, the tariff's identity. */
                                @JsonProperty("reported_model") String reportedModel) {
        static DispatchEntry from(dev.pointsman.gateway.tenancy.ProviderDispatch d) {
            return new DispatchEntry(d.getDispatchId(), d.getSequenceNo(), d.getRungNo(), d.getTryNo(),
                    d.getProvider(), d.getModel(), d.getOutcome().name(), d.getHttpStatus(), d.getErrorClass(),
                    d.getCostUsd(), d.getUsageProvenance(), d.getDispatchedAt(), d.getFinishedAt(), d.getReportedModel());
        }
    }

    // ── DTOs (snake_case like the rest of /admin/**) ───────────────────────────

    /** A page of ledger rows, newest first. */
    public record RequestPageResponse(
            List<RequestLedgerEntry> items,
            int page,
            int size,
            @JsonProperty("total_items") long totalItems,
            @JsonProperty("total_pages") int totalPages) { }

    /**
     * One usage-ledger row — every field is REAL (recorded at request end); nothing here is
     * derived or reconstructed. {@code trace_id} is null when tracing was off for that request;
     * the richer routing narrative lives in traces; provider sends are separately exposed from their durable dispatch records.
     * Failure rows (status &gt;= 400) carry error_type and tokens 0 / cost 0 (billed amounts —
     * ruled); {@code latency_ms} is null on pre-V14 rows, never invented.
     */
    public record RequestLedgerEntry(
            long id,
            @JsonProperty("org_id") UUID orgId,
            @JsonProperty("app_id") UUID appId,
            @JsonProperty("user_id") UUID userId,
            @JsonProperty("api_key_id") UUID apiKeyId,
            String model,
            String provider,
            @JsonProperty("prompt_tokens") int promptTokens,
            @JsonProperty("completion_tokens") int completionTokens,
            @JsonProperty("total_tokens") int totalTokens,
            @JsonProperty("cost_usd") BigDecimal costUsd,
            @JsonProperty("cache_hit") boolean cacheHit,
            @JsonProperty("trace_id") String traceId,
            @JsonProperty("created_at") Instant createdAt,
            Integer status,
            @JsonProperty("error_type") String errorType,
            @JsonProperty("latency_ms") Long latencyMs,
            @JsonProperty("request_id") UUID requestId) {

        static RequestLedgerEntry from(UsageEvent e) {
            return new RequestLedgerEntry(e.getId(), e.getOrgId(), e.getAppId(), e.getUserId(),
                    e.getApiKeyId(), e.getModel(), e.getProvider(), e.getPromptTokens(),
                    e.getCompletionTokens(), e.getTotalTokens(), e.getCostUsd(), e.isCacheHit(),
                    e.getTraceId(), e.getCreatedAt(), e.getStatus(), e.getErrorType(), e.getLatencyMs(), e.getRequestId());
        }
    }
}
