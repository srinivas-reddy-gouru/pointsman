package dev.pointsman.gateway.api;

import dev.pointsman.gateway.cache.CacheService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Cache invalidation admin endpoint.
 *
 * <p>Mounted under {@code /internal/**}, which {@code SecurityConfig} restricts to
 * {@code hasRole("ADMIN")} over HTTP Basic - it can flush a tenant or the whole cache, so it sits in
 * the same trust domain as the actuator's writable env. Pairs with the {@code pointsman.cache.version}
 * salt, which invalidates logically by bumping the key namespace without freeing memory.
 */
@RestController
@RequestMapping("/internal/cache")
public class CacheAdminController {

    private final CacheService cacheService;

    public CacheAdminController(CacheService cacheService) {
        this.cacheService = cacheService;
    }

    /** The Redis key-pattern metacharacters (8.19) - the ONE definition the wire refuses by too (M-3). */
    private static final java.util.regex.Pattern GLOB_METACHARACTER =
            dev.pointsman.gateway.cache.CacheInvalidationMessage.GLOB_METACHARACTER;

    /**
     * {@code DELETE /internal/cache} flushes everything;
     * {@code DELETE /internal/cache?tenant=acme} flushes one tenant's entries.
     */
    @DeleteMapping
    public ResponseEntity<Map<String, Object>> invalidate(
            @RequestParam(name = "tenant", required = false) String tenant) {
        if (tenant != null && !tenant.isBlank()) {
            String id = tenant.trim();
            // Review finding 8.19: the tenant reaches the L2 index as a key-pattern prefix, so a glob
            // here flushed EVERY tenant while this response reported one. Refused rather than
            // escaped: the honest form for everything is the tenant-less call, and a parameter must
            // mean what its response says it meant. A tenant id is a UUID or the anonymous salt;
            // neither carries a metacharacter.
            if (GLOB_METACHARACTER.matcher(id).find()) {
                return ResponseEntity.badRequest().body(Map.of("scope", "tenant", "tenant", id,
                        "status", "refused",
                        "reason", "tenant must be a literal id - glob characters (* ? [ ] \\) would "
                                + "match other tenants' namespaces; omit the parameter to flush everything"));
            }
            cacheService.invalidateTenant(id);
            return ResponseEntity.ok(Map.of("scope", "tenant", "tenant", id, "status", "ok"));
        }
        cacheService.invalidateAll();
        return ResponseEntity.ok(Map.of("scope", "all", "status", "ok"));
    }
}
