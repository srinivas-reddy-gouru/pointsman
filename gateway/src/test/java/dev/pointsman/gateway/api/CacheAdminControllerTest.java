package dev.pointsman.gateway.api;

import dev.pointsman.gateway.cache.CacheService;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class CacheAdminControllerTest {

    @Test
    void deleteWithoutTenantFlushesEverything() {
        CacheService svc = mock(CacheService.class);
        ResponseEntity<Map<String, Object>> resp = new CacheAdminController(svc).invalidate(null);

        verify(svc).invalidateAll();
        verifyNoMoreInteractions(svc);
        assertThat(resp.getBody()).containsEntry("scope", "all").containsEntry("status", "ok");
    }

    @Test
    void deleteWithTenantFlushesThatTenant() {
        CacheService svc = mock(CacheService.class);
        ResponseEntity<Map<String, Object>> resp = new CacheAdminController(svc).invalidate("  acme  ");

        verify(svc).invalidateTenant("acme"); // trimmed
        verifyNoMoreInteractions(svc);
        assertThat(resp.getBody()).containsEntry("scope", "tenant").containsEntry("tenant", "acme");
    }

    /**
     * Review finding 8.19. The tenant reached the L2 index as a key-pattern prefix, so
     * {@code ?tenant=*} flushed every tenant's entries while the response reported one tenant.
     * The metacharacters are REFUSED rather than escaped: the documented form for everything is
     * the tenant-less call, and a glob that reports a single tenant is a misreport, which is the
     * part that matters. An operator who wants all has the honest form.
     */
    @Test
    void aTenantCarryingGlobMetacharactersIsRefusedAndFlushesNothing() {
        for (String glob : new String[] {"*", "acme*", "ac?e", "[abc]", "a\\b"}) {
            CacheService svc = mock(CacheService.class);
            ResponseEntity<Map<String, Object>> resp = new CacheAdminController(svc).invalidate(glob);
            assertThat(resp.getStatusCode().value()).as("%s is refused", glob).isEqualTo(400);
            assertThat(resp.getBody()).containsEntry("status", "refused");
            verifyNoInteractions(svc);
        }
    }

    @Test
    void blankTenantIsTreatedAsFlushAll() {
        CacheService svc = mock(CacheService.class);
        new CacheAdminController(svc).invalidate("   ");
        verify(svc).invalidateAll();
    }
}
