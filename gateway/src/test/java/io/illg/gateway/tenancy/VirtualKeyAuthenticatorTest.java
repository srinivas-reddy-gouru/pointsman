package io.illg.gateway.tenancy;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for {@link VirtualKeyAuthenticator} — hash lookup, active checks, and caching. */
class VirtualKeyAuthenticatorTest {

    private final VirtualKeyRepository repo = mock(VirtualKeyRepository.class);
    private final VirtualKeyFactory factory = new VirtualKeyFactory();
    private final VirtualKeyAuthenticator authenticator = new VirtualKeyAuthenticator(repo, factory, 30);

    private VirtualKey keyFor(VirtualKeyFactory.GeneratedKey g) {
        return new VirtualKey(UUID.randomUUID(), g.keyHash(), g.keyPrefix(), "test");
    }

    @Test
    void resolvesValidActiveKey() {
        VirtualKeyFactory.GeneratedKey g = factory.newKey();
        when(repo.findByKeyHash(g.keyHash())).thenReturn(Optional.of(keyFor(g)));

        assertThat(authenticator.authenticate(g.rawKey())).isPresent();
    }

    @Test
    void rejectsUnknownKey() {
        when(repo.findByKeyHash(anyString())).thenReturn(Optional.empty());
        assertThat(authenticator.authenticate(factory.newKey().rawKey())).isEmpty();
    }

    @Test
    void rejectsBlankOrNullKeyWithoutHittingDb() {
        assertThat(authenticator.authenticate(null)).isEmpty();
        assertThat(authenticator.authenticate("   ")).isEmpty();
        verify(repo, times(0)).findByKeyHash(anyString());
    }

    @Test
    void rejectsRevokedKey() {
        VirtualKeyFactory.GeneratedKey g = factory.newKey();
        VirtualKey revoked = keyFor(g);
        revoked.setRevoked(true);
        when(repo.findByKeyHash(g.keyHash())).thenReturn(Optional.of(revoked));

        assertThat(authenticator.authenticate(g.rawKey())).isEmpty();
    }

    @Test
    void rejectsExpiredKey() {
        VirtualKeyFactory.GeneratedKey g = factory.newKey();
        VirtualKey expired = keyFor(g);
        expired.setExpiresAt(Instant.now().minus(1, ChronoUnit.HOURS));
        when(repo.findByKeyHash(g.keyHash())).thenReturn(Optional.of(expired));

        assertThat(authenticator.authenticate(g.rawKey())).isEmpty();
    }

    @Test
    void cachesTheLookupAcrossCalls() {
        VirtualKeyFactory.GeneratedKey g = factory.newKey();
        when(repo.findByKeyHash(g.keyHash())).thenReturn(Optional.of(keyFor(g)));

        authenticator.authenticate(g.rawKey());
        authenticator.authenticate(g.rawKey());

        verify(repo, times(1)).findByKeyHash(g.keyHash());   // second call served from cache
    }
}
