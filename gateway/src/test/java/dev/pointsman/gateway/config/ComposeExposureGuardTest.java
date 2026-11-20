package dev.pointsman.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F05 (September 2026 review): the quick start published Postgres, Redis and RedisInsight on every
 * host interface with a sample password and no Redis auth. Redis holds the cache and the
 * rate-limit and budget counters, so reaching it directly walks around every control the gateway
 * enforces in Java.
 *
 * <p>This closes the CLASS rather than the instance. Nothing else in the suite reads a compose
 * file, so the fix would regress silently the first time someone republishes a port for
 * convenience - which is exactly how it got there. A port in {@code docker/docker-compose.yml}
 * must be either bound to loopback or one of the two surfaces a person came to use, both of which
 * authenticate. Adding a port is then a deliberate act that edits this allow-list and says why.
 *
 * <p>Deliberately NOT covered: {@code load-test/docker-compose.yml}, which is a lab fixture that
 * publishes on purpose and says so in its own header.
 */
class ComposeExposureGuardTest {

    private static final Path ROOT = Path.of("..");

    /**
     * Host ports the default stack may publish on every interface, and why each is allowed to be.
     * {@code 8080} the gateway: refuses a request without a virtual key, except the four
     * deliberately public actuator paths (health, health/**, info, prometheus). {@code 3001} the
     * dashboard: nginx serving the SPA and proxying {@code /admin/**} and {@code /v1/**} to the
     * gateway, both authenticated.
     */
    private static final Set<String> PUBLIC_BY_DESIGN = Set.of("8080", "3001");

    /** A short mapping entry: optional bind address, host port, container port. */
    private static final Pattern PORT_ENTRY = Pattern.compile(
            "^\\s*-\\s*\"?(?<mapping>[^\"#]+?)\"?\\s*(?:#.*)?$");

    /** {@code ${POINTSMAN_GATEWAY_HOST_PORTS:-8080}} to {@code 8080}. */
    private static final Pattern VARIABLE_DEFAULT = Pattern.compile(
            "\\$\\{[A-Za-z0-9_]+:-(?<default>[^}]*)}");

    private record Mapping(String service, String raw, int line) { }

    @Test
    @DisplayName("every port the default stack publishes is loopback-bound or an authenticated ingress")
    void noServiceIsPublishedOnEveryInterfaceByAccident() throws IOException {
        List<Mapping> offenders = new ArrayList<>();
        for (Mapping m : mappings(ROOT.resolve("docker/docker-compose.yml"))) {
            if (m.raw().startsWith("127.0.0.1:") || m.raw().startsWith("[::1]:")) {
                continue;                                    // loopback: reachable only on this host
            }
            // ${NAME:-8080} carries its own colon, so resolve the default BEFORE splitting
            String resolved = VARIABLE_DEFAULT.matcher(m.raw()).replaceAll("${default}");
            int colon = resolved.indexOf(':');
            String hostPort = colon < 0 ? resolved : resolved.substring(0, colon);
            if (!PUBLIC_BY_DESIGN.contains(hostPort)) {
                offenders.add(m);
            }
        }
        assertThat(offenders)
                .as("F05: these publish on EVERY host address. Bind them to 127.0.0.1, move them to "
                        + "docker/docker-compose.dev.yml, or - if the service really is meant to be "
                        + "reachable and authenticates - add its port to PUBLIC_BY_DESIGN with the "
                        + "reason. Offenders: %s", offenders)
                .isEmpty();
    }

    @Test
    @DisplayName("the minimal stack binds its stores to loopback: reaching them is its purpose, exposing them is not")
    void theMinimalStackIsLoopbackOnly() throws IOException {
        assertThat(mappings(ROOT.resolve("docker/docker-compose.minimal.yml")))
                .allSatisfy(m -> assertThat(m.raw())
                        .as("%s publishes %s on every interface", m.service(), m.raw())
                        .startsWith("127.0.0.1:"));
    }

    @Test
    @DisplayName("the gateway does not require a HEALTHY learner to boot (R11)")
    void theLearnerIsNotABootDependency() throws IOException {
        String compose = Files.readString(ROOT.resolve("docker/docker-compose.yml"));
        int gateway = compose.indexOf("\n  gateway:");
        assertThat(gateway).as("the gateway service must exist").isPositive();
        String gatewayBlock = compose.substring(gateway);
        // the gateway's ENVIRONMENT also names policy-service (POLICY_SERVICE_URL), so anchor on
        // the depends_on block rather than the first mention of the name
        int dependsOn = gatewayBlock.indexOf("\n    depends_on:");
        assertThat(dependsOn).as("the gateway must declare its dependencies").isPositive();
        String deps = gatewayBlock.substring(dependsOn);
        deps = deps.substring(0, deps.indexOf("\n    healthcheck:") < 0 ? deps.length() : deps.indexOf("\n    healthcheck:"));
        int policy = deps.indexOf("policy-service:");
        assertThat(policy).as("the ordering dependency stays; only its condition changed").isPositive();
        assertThat(deps.substring(policy))
                .as("a learner that is down or slow to become healthy must not stop the gateway "
                        + "starting: it degrades to prior-based routing and says so")
                .contains("condition: service_started");
        assertThat(deps.substring(0, policy))
                .as("postgres and redis-stack are still gated on HEALTHY: the gateway genuinely "
                        + "cannot serve without them")
                .contains("condition: service_healthy");
    }

    /** Every {@code ports:} entry in a compose file, with the service it belongs to. */
    private static List<Mapping> mappings(Path composeFile) throws IOException {
        List<String> lines = Files.readAllLines(composeFile);
        List<Mapping> out = new ArrayList<>();
        String service = "?";
        boolean inPorts = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.matches("^  [A-Za-z0-9_-]+:\\s*$")) {
                service = line.trim().replace(":", "");
                inPorts = false;
                continue;
            }
            if (line.matches("^\\s*ports:\\s*$")) {
                inPorts = true;
                continue;
            }
            if (inPorts) {
                // an inline list — ports: ["5434:5432"] — never appears in the files this guards,
                // but a non-entry line ends the block either way
                Matcher m = PORT_ENTRY.matcher(line);
                if (line.trim().startsWith("- ") && m.matches()) {
                    out.add(new Mapping(service, m.group("mapping").trim(), i + 1));
                } else if (!line.isBlank() && !line.trim().startsWith("#")) {
                    inPorts = false;
                }
            }
        }
        return out;
    }
}
