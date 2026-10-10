package dev.pointsman.gateway.registry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * WHERE AN ADMIN-SET DESTINATION MAY POINT (batch 55, Phase D; Q10.09). docs/security.md#outbound-destinations states the
 * threat boundary; this is its application-level half.
 *
 * <p>Applied to the destinations a platform ADMIN sets through the API while the gateway runs - registry provider rows'
 * {@code base_url} (at write, import AND when the adapter's client is built, so a row stored before this rule is caught
 * too) and the external guardrail URLs. Deploy-time settings (OPENAI_BASE_URL, the policy service, Jev, Presidio) are the
 * operator's own configuration and are not judged here. No client request field chooses a destination at all.
 *
 * <p>The rule, over EVERY address the host resolves to (one bad answer refuses the destination):
 * <ul>
 *   <li>scheme http or https, a host, no user-info;</li>
 *   <li>link-local and cloud-metadata addresses (169.254.0.0/16, fe80::/10, 100.100.100.200, fd00:ec2::254) are refused
 *       unless {@code pointsman.egress.allow-link-local=true};</li>
 *   <li>loopback, private (10/8, 172.16/12, 192.168/16, fc00::/7, fec0::/10), carrier-grade NAT (100.64/10), the
 *       unspecified address and multicast are refused unless the host name, the address or a CIDR containing it is
 *       listed in {@code pointsman.egress.allowed-private} - the explicit, reviewed way to point at a self-hosted or
 *       test provider;</li>
 *   <li>a host that does not resolve is not judged - it cannot be connected to either - and is judged again whenever a
 *       client is built for it.</li>
 * </ul>
 * WHAT THIS IS NOT: egress isolation. The check runs when the destination is written and when the client is built; the
 * HTTP clients resolve again when they connect, so DNS that changes in between (rebinding) is not caught here. The
 * dynamic clients do not follow redirects, which closes the other bypass, but a deployment that needs a guarantee
 * enforces egress in the network (docs/security.md#outbound-destinations, the deployment recipe). {@code
 * pointsman.egress.enforce=false} turns the rule off, loudly.
 */
@Component
public class EgressPolicy {

    private static final Logger log = LoggerFactory.getLogger(EgressPolicy.class);
    private static final Set<String> METADATA = Set.of("100.100.100.200", "fd00:ec2:0:0:0:0:0:254", "192.0.0.192");

    /** A destination the policy refuses; the message names the rule and the address, never a credential. */
    public static final class DestinationRefused extends IllegalStateException {
        DestinationRefused(String message) {
            super(message);
        }
    }

    /** Resolution, replaceable by tests (a controlled DNS fixture: no real lookups of attacker-style names). */
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final boolean enforce;
    private final boolean allowLinkLocal;
    private final List<String> allowedNames = new ArrayList<>();
    private final List<byte[][]> allowedCidrs = new ArrayList<>();   // {network bytes, mask bytes}
    private final Resolver resolver;

    @org.springframework.beans.factory.annotation.Autowired
    public EgressPolicy(@Value("${pointsman.egress.enforce:true}") boolean enforce,
                        @Value("${pointsman.egress.allowed-private:}") String allowedPrivate,
                        @Value("${pointsman.egress.allow-link-local:false}") boolean allowLinkLocal,
                        @Value("${pointsman.egress.resolver:system}") String resolverMode) {
        this(enforce, allowedPrivate, allowLinkLocal, resolver(resolverMode));
    }

    /** The shipped default and fixed-test convenience constructor: the platform resolver. */
    public EgressPolicy(boolean enforce, String allowedPrivate, boolean allowLinkLocal) {
        this(enforce, allowedPrivate, allowLinkLocal, InetAddress::getAllByName);
    }

    /**
     * {@code system} (the default) or {@code documentation-fixture}: the test profile's DETERMINISTIC resolution, where
     * RFC 2606 names ({@code *.example}, {@code example.com/net/org} and their subdomains) answer with an RFC 5737
     * documentation address (192.0.2.10, judged public) and every other name goes to the platform resolver. The suites'
     * fake vendor hosts then reach a real decision instead of passing because they do not resolve (review 56 F1).
     * It changes the POLICY's answer only; no connection is ever made to those names.
     */
    static Resolver resolver(String mode) {
        if ("documentation-fixture".equals(mode)) {
            InetAddress documentation;
            try {
                documentation = InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, 10});
            } catch (UnknownHostException impossible) {
                throw new IllegalStateException(impossible);
            }
            InetAddress doc = documentation;
            return host -> host.endsWith(".example") || host.matches("(.+\\.)?example\\.(com|net|org)")
                    ? new InetAddress[] {doc} : InetAddress.getAllByName(host);
        }
        if (!"system".equals(mode)) {
            throw new IllegalArgumentException("pointsman.egress.resolver must be system or documentation-fixture, got " + mode);
        }
        return InetAddress::getAllByName;
    }

    public EgressPolicy(boolean enforce, String allowedPrivate, boolean allowLinkLocal, Resolver resolver) {
        this.enforce = enforce;
        this.allowLinkLocal = allowLinkLocal;
        this.resolver = resolver;
        for (String raw : (allowedPrivate == null ? "" : allowedPrivate).split(",")) {
            String e = raw.trim().toLowerCase(Locale.ROOT);
            if (e.isEmpty()) continue;
            if (e.contains("/")) {
                allowedCidrs.add(cidr(e));
            } else {
                allowedNames.add(e);
            }
        }
        if (!enforce) {
            log.warn("pointsman.egress.enforce=false: admin-set provider and guardrail destinations are NOT checked - "
                    + "link-local, metadata and private addresses are reachable through the API");
        }
    }

    private static volatile EgressPolicy active;

    /** The running gateway's policy, for the static validation paths (admin write, import, guardrail params). */
    @jakarta.annotation.PostConstruct
    void register() {
        active = this;
    }

    /** {@link #checkConfiguration} against the running policy; a no-op only where no Spring context built one. */
    public static void checkConfigurationIfActive(String url) {
        EgressPolicy p = active;
        if (p != null) {
            p.checkConfiguration(url);
        }
    }

    /** {@link #requireActivation} against the running policy; a no-op only where no Spring context built one. */
    public static void requireActivationIfActive(String url) {
        EgressPolicy p = active;
        if (p != null) {
            p.requireActivation(url);
        }
    }

    /**
     * May this destination be STORED (an admin write or import)? Refuses a destination the rule forbids; a name that
     * does not resolve yet may be stored, because storing it sends nothing - it is unverified, and cannot be activated
     * until {@link #requireActivation} succeeds.
     */
    public void checkConfiguration(String url) {
        judge(url, false);
    }

    /**
     * May a client be BUILT or a call be MADE to this destination now (review 56 F1/F2)? Only with a successful address
     * decision: a refused destination, a name that does not resolve and an empty resolution are all refused. Without
     * this, a client built for an unresolved name would connect later - resolving it again, possibly to a forbidden
     * address - without the policy ever having judged an address.
     */
    public void requireActivation(String url) {
        judge(url, true);
    }

    private void judge(String url, boolean activation) {
        if (!enforce) {
            return;
        }
        URI uri;
        try {
            uri = URI.create(url == null ? "" : url.trim());
        } catch (IllegalArgumentException e) {
            throw new DestinationRefused("destination is not a URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new DestinationRefused("destination scheme must be http or https");
        }
        if (uri.getRawUserInfo() != null) {
            throw new DestinationRefused("destination must not carry user-info");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new DestinationRefused("destination has no host");
        }
        String name = host.toLowerCase(Locale.ROOT);
        if (name.startsWith("[") && name.endsWith("]")) {
            name = name.substring(1, name.length() - 1);
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(name);
        } catch (UnknownHostException e) {
            addresses = null;
        }
        if (addresses == null || addresses.length == 0) {
            if (activation) {
                throw new DestinationRefused("destination host " + host + " has no address decision (it does not resolve); "
                        + "an unverified destination is not activated");
            }
            log.info("destination host {} does not resolve now: stored UNVERIFIED, not activated until it resolves to a "
                    + "permitted address", host);
            return;
        }
        boolean nameAllowed = allowedNames.contains(name);
        for (InetAddress a : addresses) {
            InetAddress addr = unmapped(a);
            String literal = addr.getHostAddress().toLowerCase(Locale.ROOT);
            if (addr.isLinkLocalAddress() || METADATA.contains(literal)) {
                if (!allowLinkLocal) {
                    throw new DestinationRefused("destination " + host + " resolves to link-local/metadata address " + literal
                            + " (refused; pointsman.egress.allow-link-local)");
                }
                continue;
            }
            if (internal(addr) && !nameAllowed && !allowedNames.contains(literal) && !inAllowedCidr(addr)) {
                throw new DestinationRefused("destination " + host + " resolves to internal address " + literal
                        + " (loopback/private/CGNAT/unspecified/multicast); list it in pointsman.egress.allowed-private to permit");
            }
        }
    }

    private static InetAddress unmapped(InetAddress a) {
        if (a instanceof Inet6Address v6) {
            byte[] b = v6.getAddress();
            boolean mapped = true;
            for (int i = 0; i < 10; i++) mapped &= b[i] == 0;
            mapped &= b[10] == (byte) 0xff && b[11] == (byte) 0xff;
            if (mapped) {
                try {
                    return InetAddress.getByAddress(new byte[] {b[12], b[13], b[14], b[15]});
                } catch (UnknownHostException impossible) {
                    return a;
                }
            }
        }
        return a;
    }

    static boolean internal(InetAddress a) {
        if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isAnyLocalAddress() || a.isMulticastAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int first = b[0] & 0xff, second = b[1] & 0xff;
            return first == 0 || (first == 100 && second >= 64 && second <= 127);   // 0/8, CGNAT 100.64/10
        }
        return (b[0] & 0xfe) == 0xfc;   // unique-local fc00::/7
    }

    private boolean inAllowedCidr(InetAddress a) {
        byte[] b = a.getAddress();
        for (byte[][] c : allowedCidrs) {
            if (c[0].length != b.length) continue;
            boolean match = true;
            for (int i = 0; i < b.length && match; i++) match = (b[i] & c[1][i]) == (c[0][i] & c[1][i]);
            if (match) return true;
        }
        return false;
    }

    private static byte[][] cidr(String s) {
        String[] parts = s.split("/");
        try {
            byte[] net = InetAddress.getByName(parts[0]).getAddress();   // a literal: no lookup is made for an IP
            int bits = Integer.parseInt(parts[1]);
            if (bits < 0 || bits > net.length * 8) throw new IllegalArgumentException("prefix " + bits);
            byte[] mask = new byte[net.length];
            for (int i = 0; i < bits; i++) mask[i / 8] |= (byte) (0x80 >>> (i % 8));
            return new byte[][] {net, mask};
        } catch (Exception e) {
            throw new IllegalArgumentException("pointsman.egress.allowed-private: '" + s + "' is not a CIDR", e);
        }
    }
}
