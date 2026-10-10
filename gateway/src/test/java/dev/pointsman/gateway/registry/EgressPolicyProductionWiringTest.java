package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.testsupport.DocumentationFixtureResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Review 57 F4: the SHIPPED gateway cannot select a synthetic address decision. The documentation-fixture resolver lives
 * in test sources; production wiring has no Resolver implementation, no property that selects one, and with no injected
 * bean resolves with real DNS and refuses an unresolved activation. No Spring context is built: the constructor Spring
 * uses is called directly with a real (empty or populated) bean provider.
 */
class EgressPolicyProductionWiringTest {

    private static EgressPolicy springWired(EgressPolicy.Resolver bean) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        if (bean != null) {
            factory.registerSingleton("resolver", bean);
        }
        return new EgressPolicy(true, "", false, factory.getBeanProvider(EgressPolicy.Resolver.class));
    }

    @Test
    void withNoResolverBeanTheSpringConstructorUsesRealDnsAndRefusesAnUnresolvedActivation() {
        // RFC 2606 reserves .example: real DNS never answers it, so the production policy has no address decision
        assertThatThrownBy(() -> springWired(null).requireActivation("https://api.vendor.example/v1"))
                .isInstanceOf(EgressPolicy.DestinationRefused.class).hasMessageContaining("no address decision");
        assertThatCode(() -> springWired(null).checkConfiguration("https://api.vendor.example/v1"))
                .as("storing an unresolved destination is still allowed, unverified").doesNotThrowAnyException();
    }

    @Test
    void anInjectedTestResolverIsTheOnlyWayToAnswerADocumentationName() {
        assertThatCode(() -> springWired(new DocumentationFixtureResolver()).requireActivation("https://api.vendor.example/v1"))
                .doesNotThrowAnyException();
    }

    @Test
    void theShippedConfigurationHasNoResolverSetting() throws IOException {
        try (InputStream in = EgressPolicy.class.getClassLoader().getResourceAsStream("application.yml")) {
            assertThat(in).as("main application.yml on the classpath").isNotNull();
            String yml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(yml).doesNotContainIgnoringCase("resolver").doesNotContain("documentation-fixture");
        }
    }

    @Test
    void noMainCodeConstructsAPolicyWithAHandPickedResolver() throws IOException {
        // the 4-argument constructor takes a lambda, which no class scan can see: the shipped policy is only Spring's
        Path main = Path.of("src/main/java");
        assertThat(main).as("run from the gateway module").isDirectory();
        List<String> callers;
        try (Stream<Path> files = Files.walk(main)) {
            callers = files.filter(f -> f.toString().endsWith(".java")).filter(f -> {
                try {
                    return Files.readString(f).contains("new EgressPolicy(");
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }).map(Path::toString).toList();
        }
        assertThat(callers).as("main sources constructing an EgressPolicy directly").isEmpty();
    }

    @Test
    void noMainClassImplementsTheResolverSeam() throws IOException, URISyntaxException {
        Path mainClasses = Path.of(EgressPolicy.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertThat(mainClasses.toString()).as("the MAIN output directory, not test-classes").doesNotContain("test-classes");
        List<String> implementers;
        try (Stream<Path> files = Files.walk(mainClasses)) {
            implementers = files.filter(f -> f.toString().endsWith(".class"))
                    .map(f -> mainClasses.relativize(f).toString().replace('/', '.').replace(".class", ""))
                    .filter(name -> name.startsWith("dev.pointsman.gateway"))
                    .filter(name -> {
                        try {
                            Class<?> c = Class.forName(name, false, EgressPolicy.class.getClassLoader());
                            return EgressPolicy.Resolver.class.isAssignableFrom(c) && !c.isInterface()
                                    && !Modifier.isAbstract(c.getModifiers());
                        } catch (Throwable unloadable) {
                            return false;
                        }
                    })
                    .toList();
        }
        assertThat(implementers).as("Resolver implementations shipped in the gateway").isEmpty();
        assertThat(DocumentationFixtureResolver.class.getProtectionDomain().getCodeSource().getLocation().toString())
                .as("the fixture resolver is a TEST class").contains("test-classes");
    }
}
