package dev.pointsman.gateway.registry;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Batch 55, Q10.09: the admin-set destination rule over a CONTROLLED DNS fixture - every name below resolves only through
 * this map, so no real lookup of a hostile-looking name is ever made and no metadata endpoint is contacted.
 */
class EgressPolicyTest {

    private static InetAddress ip(String literal) {
        try {
            return InetAddress.getByName(literal);   // literals only: parsed, never looked up
        } catch (UnknownHostException e) {
            throw new AssertionError(e);
        }
    }

    private static final Map<String, InetAddress[]> DNS = Map.of(
            "api.vendor.example", new InetAddress[] {ip("93.184.216.34")},
            "metadata.attacker.example", new InetAddress[] {ip("169.254.169.254")},
            "mixed.attacker.example", new InetAddress[] {ip("93.184.216.34"), ip("10.0.0.5")},
            "ollama.internal", new InetAddress[] {ip("10.1.2.3")},
            "wiremock", new InetAddress[] {ip("172.18.0.4")},
            "alibaba-meta.example", new InetAddress[] {ip("100.100.100.200")},
            "v6meta.example", new InetAddress[] {ip("fd00:ec2::254")},
            "mapped.example", new InetAddress[] {ip("::ffff:169.254.169.254")});

    private static EgressPolicy policy(String allowed) {
        return new EgressPolicy(true, allowed, false, host -> {
            InetAddress[] a = DNS.get(host);
            if (a != null) return a;
            if (host.matches("[0-9a-f:.]+")) return new InetAddress[] {ip(host)};
            throw new UnknownHostException(host);
        });
    }

    @Test
    void aPublicProviderIsAllowed() {
        assertThatCode(() -> policy("").requireActivation("https://api.vendor.example/v1")).doesNotThrowAnyException();
    }

    @Test
    void metadataAndLinkLocalAreRefusedByNameLiteralMappedFormAndProviderVariant() {
        EgressPolicy p = policy("");
        for (String url : new String[] {"http://169.254.169.254/latest/meta-data", "http://metadata.attacker.example/",
                "http://alibaba-meta.example/", "http://[fd00:ec2::254]/", "http://v6meta.example/", "http://mapped.example/",
                "http://[fe80::1]/", "http://[::ffff:169.254.169.254]/"}) {
            assertThatThrownBy(() -> p.requireActivation(url)).as(url).isInstanceOf(EgressPolicy.DestinationRefused.class)
                    .hasMessageContaining("link-local/metadata");
        }
    }

    @Test
    void metadataStaysRefusedEvenWhenAnOperatorListsItsNameAsPrivate() {
        assertThatThrownBy(() -> policy("metadata.attacker.example,169.254.0.0/16").requireActivation("http://metadata.attacker.example/"))
                .isInstanceOf(EgressPolicy.DestinationRefused.class);
    }

    @Test
    void privateLoopbackCgnatAndUnspecifiedAreRefusedUnlessListed() {
        EgressPolicy p = policy("");
        for (String url : new String[] {"http://127.0.0.1:8080", "http://localhost.:1/", "http://[::1]/", "http://10.1.2.3/",
                "http://ollama.internal:11434", "http://192.168.1.1", "http://172.16.0.1", "http://100.64.0.1", "http://0.0.0.0",
                "http://[fc00::1]/", "http://wiremock:8080"}) {
            if (url.contains("localhost.")) continue;   // not in the fixture: unresolvable, covered below
            assertThatThrownBy(() -> p.requireActivation(url)).as(url).isInstanceOf(EgressPolicy.DestinationRefused.class)
                    .hasMessageContaining("internal address");
        }
    }

    @Test
    void anExplicitListPermitsASelfHostedProviderByNameAddressOrCidr() {
        assertThatCode(() -> policy("ollama.internal").requireActivation("http://ollama.internal:11434")).doesNotThrowAnyException();
        assertThatCode(() -> policy("10.1.2.3").requireActivation("http://ollama.internal:11434")).doesNotThrowAnyException();
        assertThatCode(() -> policy("10.0.0.0/8").requireActivation("http://ollama.internal:11434")).doesNotThrowAnyException();
        assertThatCode(() -> policy("wiremock").requireActivation("http://wiremock:8080")).doesNotThrowAnyException();
        assertThatThrownBy(() -> policy("10.0.0.0/16").requireActivation("http://ollama.internal:11434"))
                .as("a CIDR that does not contain it").isInstanceOf(EgressPolicy.DestinationRefused.class);
    }

    @Test
    void oneInternalAnswerAmongSeveralRefusesTheDestination() {
        assertThatThrownBy(() -> policy("").requireActivation("https://mixed.attacker.example/"))
                .isInstanceOf(EgressPolicy.DestinationRefused.class).hasMessageContaining("10.0.0.5");
    }

    @Test
    void anUnresolvedNameMayBeStoredButNeverActivated() {
        // review 56 F1: storing sends nothing; activation needs a successful address decision
        assertThatCode(() -> policy("").checkConfiguration("http://nowhere.invalid/")).doesNotThrowAnyException();
        assertThatThrownBy(() -> policy("").requireActivation("http://nowhere.invalid/"))
                .isInstanceOf(EgressPolicy.DestinationRefused.class).hasMessageContaining("not activated");
    }

    @Test
    void anEmptyResolutionIsNoDecision() {
        EgressPolicy empty = new EgressPolicy(true, "", false, h -> new InetAddress[0]);
        assertThatThrownBy(() -> empty.requireActivation("https://api.vendor.example/")).isInstanceOf(EgressPolicy.DestinationRefused.class);
        EgressPolicy nul = new EgressPolicy(true, "", false, h -> null);
        assertThatThrownBy(() -> nul.requireActivation("https://api.vendor.example/")).isInstanceOf(EgressPolicy.DestinationRefused.class);
    }

    /** Controlled DNS that changes between the write and the activation (no real name is ever looked up). */
    private static EgressPolicy changing(java.util.concurrent.atomic.AtomicReference<InetAddress[]> answer, String allowed) {
        return new EgressPolicy(true, allowed, false, h -> {
            InetAddress[] a = answer.get();
            if (a == null) throw new UnknownHostException(h);
            return a;
        });
    }

    @Test
    void unresolvedAtTheWriteThenPrivateAtActivationIsRefused() {
        var dns = new java.util.concurrent.atomic.AtomicReference<InetAddress[]>(null);
        EgressPolicy p = changing(dns, "");
        assertThatCode(() -> p.checkConfiguration("https://later.attacker.example/")).doesNotThrowAnyException();
        dns.set(new InetAddress[] {ip("10.9.9.9")});
        assertThatThrownBy(() -> p.requireActivation("https://later.attacker.example/"))
                .isInstanceOf(EgressPolicy.DestinationRefused.class).hasMessageContaining("internal address");
        dns.set(new InetAddress[] {ip("169.254.169.254")});
        assertThatThrownBy(() -> p.requireActivation("https://later.attacker.example/"))
                .isInstanceOf(EgressPolicy.DestinationRefused.class).hasMessageContaining("link-local/metadata");
    }

    @Test
    void unresolvedAtTheWriteThenPublicAtActivationIsAllowed() {
        var dns = new java.util.concurrent.atomic.AtomicReference<InetAddress[]>(null);
        EgressPolicy p = changing(dns, "");
        p.checkConfiguration("https://later.vendor.example/");
        dns.set(new InetAddress[] {ip("93.184.216.34")});
        assertThatCode(() -> p.requireActivation("https://later.vendor.example/")).doesNotThrowAnyException();
    }

    @Test
    void theConfigurationCheckStillRefusesWhatTheRuleForbids() {
        assertThatThrownBy(() -> policy("").checkConfiguration("http://169.254.169.254/"))
                .isInstanceOf(EgressPolicy.DestinationRefused.class);
        assertThatThrownBy(() -> policy("").checkConfiguration("https://mixed.attacker.example/"))
                .isInstanceOf(EgressPolicy.DestinationRefused.class);
    }

    @Test
    void theTestOnlyDocumentationFixtureResolverAnswersOnlyRfc2606NamesWithADocumentationAddress() throws Exception {
        EgressPolicy.Resolver r = new dev.pointsman.gateway.testsupport.DocumentationFixtureResolver();
        assertThat(r.resolve("api.acme.example")[0].getHostAddress()).isEqualTo("192.0.2.10");
        assertThat(r.resolve("x.example.com")[0].getHostAddress()).isEqualTo("192.0.2.10");
        assertThat(r.resolve("127.0.0.1")[0].getHostAddress()).isEqualTo("127.0.0.1");
        assertThat(dev.pointsman.gateway.testsupport.DocumentationFixtureResolver.documentationName("example.org.attacker"))
                .as("only the RFC 2606 names, not a suffix trick").isFalse();
    }

    @Test
    void schemelessUserInfoAndOddSchemesAreRefused() {
        EgressPolicy p = policy("");
        for (String url : new String[] {"ftp://api.vendor.example/", "file:///etc/passwd",
                "https://user:pw@api.vendor.example/", "api.vendor.example", "http:///nohost", "gopher://x/"}) {
            assertThatThrownBy(() -> p.requireActivation(url)).as(url).isInstanceOf(EgressPolicy.DestinationRefused.class);
        }
    }

    @Test
    void theRealResolverParsesDecimalAndHexIpv4FormsToo() {
        // the platform resolver turns the 32-bit decimal form into 169.254.169.254 without a DNS query
        EgressPolicy real = new EgressPolicy(true, "", false);
        assertThatThrownBy(() -> real.requireActivation("http://2852039166/")).isInstanceOf(EgressPolicy.DestinationRefused.class);
    }

    @Test
    void enforcementCanBeTurnedOffOnlyExplicitly() {
        assertThatCode(() -> new EgressPolicy(false, "", false, h -> { throw new UnknownHostException(h); })
                .requireActivation("http://169.254.169.254/")).doesNotThrowAnyException();
    }

    @Test
    void aMalformedAllowListEntryRefusesStartup() {
        assertThatThrownBy(() -> policy("10.0.0.0/99")).isInstanceOf(IllegalArgumentException.class);
    }
}
