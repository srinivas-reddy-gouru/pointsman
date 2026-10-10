package dev.pointsman.gateway.testsupport;

import dev.pointsman.gateway.registry.EgressPolicy;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * THE TEST PROFILE'S DETERMINISTIC RESOLUTION FOR THE EGRESS POLICY (review 56 F1; moved out of production by review 57
 * F4). RFC 2606 names - {@code *.example} and {@code example.com/net/org} with their subdomains - answer with the RFC 5737
 * documentation address 192.0.2.10 (judged public), so the suites' fake vendor hosts reach a real activation decision
 * instead of passing because they do not resolve; every other name goes to the platform resolver, so loopback WireMock
 * stays loopback and is judged by the allow list exactly as in a deployment.
 *
 * <p>It lives in TEST sources and is a {@code @Profile("test")} component, picked up by the gateway's component scan only
 * in test-profile contexts. The shipped gateway has no Resolver bean and no property that selects one
 * (EgressPolicyProductionWiringTest). It changes the POLICY's answer only; nothing in the suites connects to those names.
 */
@Component
@Profile("test")
public class DocumentationFixtureResolver implements EgressPolicy.Resolver {

    static final InetAddress DOCUMENTATION;

    static {
        try {
            DOCUMENTATION = InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, 10});
        } catch (UnknownHostException impossible) {
            throw new ExceptionInInitializerError(impossible);
        }
    }

    public static boolean documentationName(String host) {
        return host.endsWith(".example") || host.matches("(.+\\.)?example\\.(com|net|org)");
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        return documentationName(host) ? new InetAddress[] {DOCUMENTATION} : InetAddress.getAllByName(host);
    }
}
