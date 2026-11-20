package dev.pointsman.gateway.security;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.testkit.SecurityGuard;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 2a security guard — SSRF (review §G-1: LiteLLM's nested-{@code base_url} full-read SSRF → IMDS
 * credential theft). The gateway's upstreams come from the admin {@code RegistryProvider}, NEVER the request
 * body, so a client-supplied {@code base_url}/{@code api_base} is a Jackson unknown field that is dropped —
 * the SSRF sink is architecturally absent. This proves the request DTO cannot carry an upstream destination.
 *
 * <p><b>Sink-mutation (reintroduce the sink → red):</b> add a {@code String baseUrl} component to
 * {@link ChatCompletionRequest} — the first step of reintroducing the LiteLLM vulnerability — and this
 * reddens on the new url-shaped component.
 */
@Tag("security-guard")
class SsrfGuardTest {

    private static final String[] URL_LIKE = {"url", "baseurl", "apibase", "api_base", "endpoint", "host", "uri"};

    @Test
    void theRequestDtoCannotCarryAnUpstreamUrl() {
        for (RecordComponent c : ChatCompletionRequest.class.getRecordComponents()) {
            String name = c.getName().toLowerCase().replace("_", "");
            boolean urlShaped = Arrays.stream(URL_LIKE).anyMatch(name::contains);
            SecurityGuard.assertRejected("request component '" + c.getName() + "' as an upstream sink", !urlShaped);
        }
    }

    @Test
    void aClientSuppliedBaseUrlIsNotAConstructorParam_soItCannotBind() {
        // Belt-and-braces: no constructor of the request DTO accepts a url-shaped parameter, so even a
        // future @JsonCreator can't quietly bind one.
        boolean anyUrlParam = Arrays.stream(ChatCompletionRequest.class.getDeclaredConstructors())
                .flatMap(ctor -> Arrays.stream(ctor.getParameters()))
                .anyMatch(p -> {
                    String n = p.getName().toLowerCase().replace("_", "");
                    return Arrays.stream(URL_LIKE).anyMatch(n::contains);
                });
        assertThat(anyUrlParam)
                .as("G-1: no ChatCompletionRequest constructor binds a client-supplied upstream URL")
                .isFalse();
    }
}
