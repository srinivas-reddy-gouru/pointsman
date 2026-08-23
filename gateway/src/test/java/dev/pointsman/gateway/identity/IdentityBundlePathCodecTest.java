package dev.pointsman.gateway.identity;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import dev.pointsman.gateway.core.shadow.ScopePathShadow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arc D2: the resolved path in the L2 JSON contract. Two properties, because the L2 cache is
 * where a schema change bites weeks later:
 *
 * <ul>
 *   <li>ROUND-TRIP: a bundle carrying a real path serializes and comes back path-equal - the
 *       AllowPolicy polymorphism precedent extended to ScopePath, whose canonical constructor
 *       RE-VALIDATES on deserialization, so a corrupt entry throws into fromJson's catch and
 *       falls through to Postgres rather than being served.</li>
 *   <li>NULL TOLERANCE: an entry written BEFORE the field existed deserializes with a null
 *       path (and a null scopeId before that) - the degradation the request path counts,
 *       never an error. Pinned against a literal pre-D2 JSON, not a re-serialized bundle,
 *       because the old spelling is the thing old caches actually hold.</li>
 * </ul>
 */
class IdentityBundlePathCodecTest {

    /** The production shape: Boot's auto-configured mapper carries the parameter-names module. */
    private final JsonMapper json = JsonMapper.builder()
            .addModule(new ParameterNamesModule()).build();

    @Test
    @DisplayName("a bundle with a path round-trips the L2 codec path-equal")
    void roundTripsThePath() throws Exception {
        UUID orgId = UUID.randomUUID();
        UUID appId = UUID.randomUUID();
        ScopePath path = ScopePathShadow.derive(appId, orgId).path();
        IdentityBundle bundle = new IdentityBundle(UUID.randomUUID(), true, orgId, appId, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                AllowPolicy.inherit(), null, null, null, null, null, null, null,
                dev.pointsman.gateway.core.store.Derivation.appScopeId(appId), path);

        IdentityBundle back = json.readValue(json.writeValueAsString(bundle), IdentityBundle.class);

        assertThat(back.resolvedPath()).isEqualTo(path);
        assertThat(back.resolvedPath().fromTargetToRoot().get(0).kind())
                .isEqualTo(ScopeRef.Kind.GROUP);
    }

    @Test
    @DisplayName("a pre-D2 entry deserializes with a null path - degradation, never an error")
    void oldEntriesDeserializeWithNullPath() throws Exception {
        // the literal old spelling: no scopeId, no resolvedPath anywhere in the JSON
        String preD2 = """
                {"keyId":"%s","active":true,"orgId":null,"appId":null,"userId":null,
                 "keyLimits":{"concurrency":null},"userLimits":{"concurrency":null},
                 "appLimits":{"concurrency":null},"orgLimits":{"concurrency":null},
                 "orgAllow":{"kind":"inherit"},"appAllow":{"kind":"inherit"},
                 "userAllow":{"kind":"inherit"},"keyAllow":{"kind":"inherit"},
                 "defaultModel":null,"resolutionUnknownModel":null,"resolutionOnDenied":null,
                 "successorInheritsAllowlist":null,"fallbackMode":null,"routePreference":null,
                 "rotationExpiresAt":null}
                """.formatted(UUID.randomUUID());

        IdentityBundle back = json.readValue(preD2, IdentityBundle.class);

        assertThat(back.scopeId()).isNull();
        assertThat(back.resolvedPath()).isNull();
        assertThat(back.active()).isTrue();
    }
}
