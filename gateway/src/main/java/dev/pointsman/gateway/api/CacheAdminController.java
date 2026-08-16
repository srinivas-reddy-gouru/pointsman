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
 * <p>Mounted under {@code /internal/**}, which {@code SecurityConfig} currently leaves open — it can
 * flush a tenant or the whole cache, so <strong>restrict it to a private network / add auth before
 * production</strong> (Week 7 virtual-key auth). Pairs with the {@code pointsman.cache.version} salt,
 * which invalidates logically by bumping the key namespace without freeing memory.
 */
@RestController
@RequestMapping("/internal/cache")
public class CacheAdminController {

    private final CacheService cacheService;

    public CacheAdminController(CacheService cacheService) {
        this.cacheService = cacheService;
    }

    /**
     * {@code DELETE /internal/cache} flushes everything;
     * {@code DELETE /internal/cache?tenant=acme} flushes one tenant's entries.
     */
    @DeleteMapping
    public ResponseEntity<Map<String, Object>> invalidate(
            @RequestParam(name = "tenant", required = false) String tenant) {
        if (tenant != null && !tenant.isBlank()) {
            cacheService.invalidateTenant(tenant.trim());
            return ResponseEntity.ok(Map.of("scope", "tenant", "tenant", tenant.trim(), "status", "ok"));
        }
        cacheService.invalidateAll();
        return ResponseEntity.ok(Map.of("scope", "all", "status", "ok"));
    }
}
