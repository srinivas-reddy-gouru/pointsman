package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.identity.KeyKind;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit-level proof of the resolver's failure contract: a transient Postgres error <b>propagates</b>
 * (so the filter maps it to 503) rather than being cached as a negative entry or converted to
 * "unknown key" (which would 401 valid keys during a DB blip). No containers — repositories are mocked
 * and Redis is absent, so this exercises the L1 + Postgres path directly.
 */
class IdentityResolverErrorTest {

    private final ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
    private final OrganizationRepository orgs = mock(OrganizationRepository.class);
    private final AppRepository apps = mock(AppRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccounts = mock(dev.pointsman.gateway.tenancy.AdminAccountRepository.class);
    private final ApiKeyFactory keyFactory = new ApiKeyFactory("test-pepper", new KeyFormat("test"));
    private final JsonMapper json = JsonMapper.builder().addModule(new ParameterNamesModule()).build();

    private final IdentityResolver resolver = new IdentityResolver(
            apiKeys, orgs, apps, users, adminAccounts, keyFactory, Optional.empty(), json, null /* CoreStore - no scopes in this slice */,
            50_000, 10, 3, 60, 5, 0.2);

    @Test
    void blankOrNullKeyResolvesEmptyWithoutTouchingTheStore() {
        // Garbage credentials short-circuit before any I/O — no DB round trip per bogus request.
        assertThat(resolver.resolve(null)).isEmpty();
        assertThat(resolver.resolve("")).isEmpty();
        assertThat(resolver.resolve("   ")).isEmpty();
        verifyNoInteractions(apiKeys);
    }

    @Test
    void dbExceptionPropagatesAndIsNotCached() {
        ApiKeyFactory.GeneratedKey gk = keyFactory.newKey();
        String hash = keyFactory.hash(gk.rawKey());

        // Postgres is down → the lookup throws.
        when(apiKeys.findByKeyHash(anyString()))
                .thenThrow(new DataAccessResourceFailureException("Postgres unavailable"));

        // The resolver propagates it (→ 503) rather than returning empty (→ would 401 a valid key).
        assertThatThrownBy(() -> resolver.resolve(gk.rawKey())).isInstanceOf(DataAccessException.class);

        // Postgres recovers and the key now exists. If the earlier exception (or an empty) had been
        // cached, this would still throw / return empty. It resolves → nothing was poisoned in L1.
        reset(apiKeys);
        when(apiKeys.findByKeyHash(hash)).thenReturn(Optional.of(new ApiKey(hash, gk.keyPrefix(), KeyKind.SERVICE, null)));

        Optional<IdentityBundle> resolved = resolver.resolve(gk.rawKey());
        assertThat(resolved).isPresent();
        assertThat(resolved.get().active()).isTrue();   // standalone key (no parents) → active
    }
}
