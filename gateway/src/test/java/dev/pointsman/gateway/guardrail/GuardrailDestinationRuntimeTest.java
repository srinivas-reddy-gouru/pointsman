package dev.pointsman.gateway.guardrail;

import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.rules.WebhookGuardrail;
import dev.pointsman.gateway.guardrail.settings.GuardrailSetting;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettingRepository;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettings;
import dev.pointsman.gateway.registry.EgressPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Review 56 F2: an ADMIN-set guardrail destination (the global settings row - including one stored before the
 * destination rule existed) is judged on the CALL path, through the real transport; a deploy-time boot URL is the
 * operator's own configuration and is not. A refused destination receives no request, and the rule fails by its own
 * posture (it throws, which the chain turns into couldn't-run). Also: the transport itself never follows a redirect.
 */
class GuardrailDestinationRuntimeTest {

    private static HttpServer stub;
    private static final AtomicInteger hookHits = new AtomicInteger();
    private static final AtomicInteger redirectTargetHits = new AtomicInteger();
    private Object previous;

    @BeforeAll
    static void start() throws Exception {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/hook", ex -> {
            hookHits.incrementAndGet();
            byte[] b = "{\"verdict\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        stub.createContext("/redir", ex -> {   // /redir?<status>: a redirect with that status (default 302) to /target
            String q = ex.getRequestURI().getQuery();
            ex.getResponseHeaders().add("Location", "http://127.0.0.1:" + stub.getAddress().getPort() + "/target");
            ex.sendResponseHeaders(q == null ? 302 : Integer.parseInt(q), -1);
            ex.close();
        });
        stub.createContext("/target", ex -> {
            redirectTargetHits.incrementAndGet();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        stub.start();
    }

    @AfterAll
    static void stop() {
        stub.stop(0);
    }

    @BeforeEach
    void savePolicy() throws Exception {
        previous = activeField().get(null);
        hookHits.set(0);
        redirectTargetHits.set(0);
    }

    @AfterEach
    void restorePolicy() throws Exception {
        activeField().set(null, previous);
    }

    private static java.lang.reflect.Field activeField() throws Exception {
        java.lang.reflect.Field f = EgressPolicy.class.getDeclaredField("active");
        f.setAccessible(true);
        return f;
    }

    private static void policy(EgressPolicy p) throws Exception {
        activeField().set(null, p);
    }

    private static String local(String path) {
        return "http://127.0.0.1:" + stub.getAddress().getPort() + path;
    }

    /** A webhook rule whose BOOT url is {@code bootUrl} and whose global settings row (admin-set) carries {@code rowUrl}. */
    private static WebhookGuardrail rule(String bootUrl, String rowUrl) {
        WebhookGuardrail rule = new WebhookGuardrail(new WebhookGuardrail.WebhookProperties(
                true, "enforce", bootUrl, null, null, 2000, true), new RestClientTransport());
        if (rowUrl != null) {
            GuardrailSettingRepository repo = mock(GuardrailSettingRepository.class);
            when(repo.findAll()).thenReturn(List.of(new GuardrailSetting("webhook", true, "enforce", Map.of("url", rowUrl))));
            GuardrailSettings settings = new GuardrailSettings(repo);
            settings.reload();
            ((AbstractGuardrail) rule).setGuardrailSettings(settings);
        }
        return rule;
    }

    private static GuardrailContext ctx() {
        ChatCompletionRequest r = new ChatCompletionRequest("m", List.of(new ChatMessage("user", "hi")), null, null, false);
        return new GuardrailContext(Stage.INPUT, r, null, "tenant-a");
    }

    @Test
    void aStoredAdminDestinationToAnUnlistedInternalAddressReceivesNoRequest() throws Exception {
        policy(new EgressPolicy(true, "", false));   // the shipped default: loopback not listed
        WebhookGuardrail r = rule("https://hooks.example/boot", local("/hook"));

        assertThatThrownBy(() -> r.inspect(ctx())).isInstanceOf(IllegalStateException.class);
        assertThat(hookHits.get()).as("the refused destination was never called").isZero();
    }

    @Test
    void aStoredAdminDestinationThatDoesNotResolveIsNotActivated() throws Exception {
        policy(new EgressPolicy(true, "", false, h -> { throw new UnknownHostException(h); }));
        WebhookGuardrail r = rule("https://hooks.example/boot", local("/hook"));

        assertThatThrownBy(() -> r.inspect(ctx())).isInstanceOf(IllegalStateException.class);
        assertThat(hookHits.get()).isZero();
    }

    @Test
    void anExplicitlyListedDestinationIsCalled() throws Exception {
        policy(new EgressPolicy(true, "127.0.0.1", false));
        WebhookGuardrail r = rule("https://hooks.example/boot", local("/hook"));

        r.inspect(ctx());
        assertThat(hookHits.get()).as("positive control: the listed self-hosted webhook is reached").isEqualTo(1);
    }

    @Test
    void theOperatorsBootDestinationIsNotJudged() throws Exception {
        policy(new EgressPolicy(true, "", false));
        WebhookGuardrail r = rule(local("/hook"), null);   // deploy-time configuration only, no admin row

        r.inspect(ctx());
        assertThat(hookHits.get()).isEqualTo(1);
    }

    /** Review 57: one 302 is not every redirect - each status the guardrail transport could be asked to follow. */
    @org.junit.jupiter.params.ParameterizedTest(name = "status {0}")
    @org.junit.jupiter.params.provider.ValueSource(ints = {301, 302, 303, 307, 308})
    void theTransportItselfNeverFollowsARedirect(int status) throws Exception {
        policy(new EgressPolicy(true, "127.0.0.1", false));
        WebhookGuardrail r = rule("https://hooks.example/boot", local("/redir?" + status));

        assertThatThrownBy(() -> r.inspect(ctx())).as("status %d", status).isInstanceOf(IllegalStateException.class);
        assertThat(redirectTargetHits.get()).as("the Location of a %d was never followed", status).isZero();
    }
}
