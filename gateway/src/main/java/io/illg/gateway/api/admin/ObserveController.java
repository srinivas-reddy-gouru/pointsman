package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.core.shadow.ShadowAuthz.TargetKind;
import io.illg.gateway.tenancy.AdminException;
import io.illg.gateway.tenancy.ControlPlaneAuthz;
import io.illg.gateway.tenancy.GatewayUserPrincipal;
import io.illg.gateway.tenancy.Role;
import io.illg.gateway.tenancy.UsageEvent;
import io.illg.gateway.tenancy.UsageEventRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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
 * latency). The ladder's attempt-by-attempt story stays in traces (O-6), never here. The one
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

    public ObserveController(UsageEventRepository usageEvents, ControlPlaneAuthz authz) {
        this.usageEvents = usageEvents;
        this.authz = authz;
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
                io.illg.gateway.core.grant.Role.VIEWER,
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
    @PreAuthorize("hasRole('ADMIN') or hasRole('TENANT_ADMIN') or hasRole('VIEWER')")
    public RequestLedgerEntry getRequest(@PathVariable long id) {
        UsageEvent event = usageEvents.findById(id)
                .orElseThrow(() -> AdminException.notFound("unknown request " + id));
        requireVisibleToPrincipal(event);
        return RequestLedgerEntry.from(event);
    }

    /**
     * The read-side id-probe gate (same shape as {@code KeyScope}): a principal carrying an
     * orgId (TENANT_ADMIN/VIEWER) may only see rows of that org; ADMIN (orgId null) sees all.
     * Foreign = the SAME 404 as missing — never a 403 that confirms existence.
     */
    private void requireVisibleToPrincipal(UsageEvent event) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal principal
                && principal.getOrgId() != null
                && !principal.getOrgId().equals(event.getOrgId())) {
            throw AdminException.notFound("unknown request " + event.getId());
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
     * the routing narrative (resolution, rung path, attempts) lives in the trace, not Postgres.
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
            @JsonProperty("latency_ms") Long latencyMs) {

        static RequestLedgerEntry from(UsageEvent e) {
            return new RequestLedgerEntry(e.getId(), e.getOrgId(), e.getAppId(), e.getUserId(),
                    e.getApiKeyId(), e.getModel(), e.getProvider(), e.getPromptTokens(),
                    e.getCompletionTokens(), e.getTotalTokens(), e.getCostUsd(), e.isCacheHit(),
                    e.getTraceId(), e.getCreatedAt(), e.getStatus(), e.getErrorType(), e.getLatencyMs());
        }
    }
}
