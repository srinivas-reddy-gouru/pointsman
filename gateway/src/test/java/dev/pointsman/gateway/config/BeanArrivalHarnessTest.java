package dev.pointsman.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.UnboundConfigurationPropertiesException;
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.test.context.ActiveProfiles;

/**
 * M-BEAN-ARRIVAL: the framework builds what the code declares, and what the files declare
 * reaches the code.
 *
 * <p>The audit behind this (2026-09-03) found 84 of 203 Spring-managed classes never named in any
 * context-backed test; every test built them with {@code new}. That single shape explains five
 * settings declared and never routed, two beans that ran silently degraded while their javadocs
 * described shared behaviour, and a breaker created first by the component without the rule.
 * The arithmetic was proven every time. Construction and arrival never were.
 *
 * <p>Three checks, each proving one thing the others do not:
 * <ol>
 *   <li><b>Presence.</b> Every managed class and every {@code @Bean} method is realised in a real
 *       context - EXACTLY when its {@code @ConditionalOnProperty} says so, evaluated against that
 *       context's own environment. Not "the context loads", which was true throughout every
 *       defect above: each class is looked up by name.</li>
 *   <li><b>Both branches.</b> The same checks run in the shipped-default context and in a
 *       flags-on context, so a gated bean is proven present under its flag and absent without it.
 *       The gates neither context can reach (they need Redis, a model download, a hosted
 *       embedder) are NAMED in {@link #UNPROVEN_HERE}, and the set must match exactly: a new
 *       conditional bean that nobody proves fails the build instead of quietly not running,
 *       which is the estate's own skip-guard discipline applied to itself.</li>
 *   <li><b>Arrival.</b> Every {@code @ConfigurationProperties} type is bound with Spring Boot's
 *       own {@code NoUnboundElementsBindHandler}: a key under a bound prefix that no component
 *       consumes and no {@code @Value} or {@code Environment} read names anywhere is a setting
 *       declared and never routed - the exact class of the five.</li>
 * </ol>
 *
 * <p>What this cannot see, said plainly: creation ORDER. The breaker defect was two components
 * racing to create one object by name, and presence in a finished context is blind to who won.
 * {@code ResilienceDefaultsGuardTest} closes that for the resilience registries; the other
 * create-by-lookup sites are single-creator caches. And the environment layer's map-key binding
 * gap ({@code RewardPropertiesBindingTest}) is a property of env-var spelling, which a yaml-fed
 * context does not exercise.
 */
class BeanArrivalHarnessTest {

    /** Imported per call and dropped: the estate runs 52 contexts in one JVM at a quarter of the
     *  host's RAM, and a static import of the whole codebase retained for the JVM's life was part
     *  of what pushed the 2026-09-03 gate run into a heap-full GC spiral at class 367. */
    static JavaClasses production() {
        return new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("dev.pointsman.gateway");
    }

    /**
     * The flags the second context turns on. EXACTLY BanditStateApiTest's configuration, so the
     * context is the one already cached rather than a new one: the suite holds 52 distinct
     * contexts in one JVM and the cache 32, and two more (the first cut of this harness) sent
     * the gate run into a heap-full spiral. A context-neutral harness proves the same thing.
     */
    static final Map<String, String> FLAGS_ON = Map.of("pointsman.bandit.enabled", "true");

    /**
     * Gates neither shared context reaches, each with the test that proves it or the reason
     * none can. Exact-set: adding a gated bean means a context here reaches it or its line is
     * added with a reason, never silence.
     */
    static final Map<String, String> UNPROVEN_HERE = new TreeMap<>(Map.ofEntries(
            Map.entry("pointsman.cache.embedder=auto", "THE SHIPPED DEFAULT, and no context test reaches it: the test profile pins embedder=hashing everywhere, and auto tries the 90MB MiniLM model with a loud hashing fallback - filed 2026-09-03"),
            Map.entry("pointsman.cache.verification=none", "proven by VerifierDefaultTest"),
            Map.entry("pointsman.jev.enabled=true", "proven by JevConfigurationTest: absent by default, refuses missing opt-ins, wired with explicit opt-ins; fake key, no inference"),
            Map.entry("pointsman.observability.otel.enabled=true", "proven by OtelFlagMatrixTest and WithOtelTracing contexts"),
            Map.entry("pointsman.observability.otel.capture-content=true", "content capture is a nested config under the otel gate; OtelFlagMatrixTest covers the gate, nobody the nested flag"),
            Map.entry("pointsman.redis.enabled=true", "needs a live Redis: BootWithoutRedisTest boots the flag against an unreachable one; the Testcontainers tier proves the store"),
            Map.entry("pointsman.usage.refusal-evidence.enabled=true", "proven by JournalRefusalFailureRowTest: the optional writer is wired and captured sync/stream refusal records are joined to real PostgreSQL, Redis and provider evidence"),
            Map.entry("pointsman.cache.vector-backend=redis", "needs RediSearch: RedisVectorIndexBootTest and the Testcontainers cache tier"),
            Map.entry("pointsman.cache.embedder=minilm", "downloads a 90MB model: gated -Dpointsman.test.minilm=true (MiniLmTextEmbedderTest)"),
            Map.entry("pointsman.cache.embedder=hosted", "needs an embeddings endpoint and a declared window: HostedEmbedderTest builds it by hand"),
            Map.entry("pointsman.quality.enabled=true", "proven by QualityEndToEndTest (a context with the flag on wires the strategy, snapshot and policy service and serves through them); off, a quality group refuses startup (QualityStrategyRegistrationTest)"),
            Map.entry("pointsman.quality.judge.enabled=true", "proven by QualityAuditEndToEndTest (a context with the judge on, a test-only provider, payload consent and an operator account) and QualityJudgeTest"),
            Map.entry("pointsman.quality.observation.decision-only=true", "NOT proven by a booted context: QualityObservationRouterTest constructs the observer and wires it into a real router by hand"),
            Map.entry("pointsman.quality.observation.alternative-answers=true", "NOT proven by a booted context: QualityObservationRouterTest constructs the collector by hand with a recording allowance and a fake provider"),
            Map.entry("pointsman.quality.cascade.enabled=true", "proven by QualityCascadeEndToEndTest (a context with the cascade, an operator account and a quality group serves, escalates and refuses through the real controller)")));

    // ---- what a gate means ------------------------------------------------------------------

    record Gate(String property, String havingValue, boolean matchIfMissing) {
        boolean expects(Environment env) {
            String v = env.getProperty(property);
            if (v == null) return matchIfMissing;
            if (havingValue.isEmpty()) return !"false".equalsIgnoreCase(v);
            return havingValue.equalsIgnoreCase(v);
        }
        String key() { return property + "=" + (havingValue.isEmpty() ? "true" : havingValue); }
    }

    static Optional<Gate> gateOf(AnnotatedElement e) {
        ConditionalOnProperty c = e.getAnnotation(ConditionalOnProperty.class);
        if (c == null) return Optional.empty();
        String[] names = c.name().length > 0 ? c.name() : c.value();
        String name = (c.prefix().isEmpty() ? "" : c.prefix() + ".") + names[0];
        return Optional.of(new Gate(name, c.havingValue(), c.matchIfMissing()));
    }

    /** A condition this harness does not evaluate (missing-bean, tracing-enabled, profiles). */
    static boolean hasOtherCondition(AnnotatedElement e) {
        for (Annotation a : e.getAnnotations()) {
            String n = a.annotationType().getSimpleName();
            if (n.startsWith("ConditionalOn") && !n.equals("ConditionalOnProperty")) return true;
            if (n.equals("Profile")) return true;
        }
        return false;
    }

    /** The gates on a class and on every enclosing class: a nested config inherits its outer gate. */
    static List<Gate> gatesOn(Class<?> c) {
        List<Gate> gates = new ArrayList<>();
        for (Class<?> k = c; k != null; k = k.getEnclosingClass()) gateOf(k).ifPresent(gates::add);
        return gates;
    }

    static boolean otherConditionOn(Class<?> c) {
        for (Class<?> k = c; k != null; k = k.getEnclosingClass()) if (hasOtherCondition(k)) return true;
        return false;
    }

    // ---- what is managed ---------------------------------------------------------------------

    static final Set<Class<? extends Annotation>> STEREOTYPES = Set.of(
            Component.class, Configuration.class, org.springframework.stereotype.Service.class,
            org.springframework.stereotype.Repository.class, org.springframework.stereotype.Controller.class,
            org.springframework.web.bind.annotation.RestController.class);

    static List<Class<?>> managedClasses() {
        List<Class<?>> out = new ArrayList<>();
        for (var jc : production()) {
            Class<?> c = jc.reflect();
            if (c.isInterface() || c.isAnnotation() || Modifier.isAbstract(c.getModifiers())) continue;
            if (c.getEnclosingClass() != null && !Modifier.isStatic(c.getModifiers())) continue;
            boolean managed = STEREOTYPES.stream().anyMatch(c::isAnnotationPresent);
            if (managed) out.add(c);
        }
        out.sort(java.util.Comparator.comparing(Class::getName));
        return out;
    }

    static List<Method> beanMethods() {
        List<Method> out = new ArrayList<>();
        for (Class<?> c : managedClasses()) {
            for (Method m : c.getDeclaredMethods()) if (m.isAnnotationPresent(Bean.class)) out.add(m);
        }
        return out;
    }

    static String beanName(Method m) {
        Bean b = m.getAnnotation(Bean.class);
        String[] names = b.name().length > 0 ? b.name() : b.value();
        return names.length > 0 ? names[0] : m.getName();
    }

    // ---- the checks, run in every context --------------------------------------------------

    abstract static class Arrival {

        @Autowired ApplicationContext ctx;
        @Autowired Environment env;

        @Test
        @DisplayName("M-BEAN-ARRIVAL: every managed class is a bean exactly when its gate says so")
        void everyManagedClassIsRealisedAsItsGateSays() {
            List<String> wrong = new ArrayList<>();
            int checked = 0;
            for (Class<?> c : managedClasses()) {
                if (otherConditionOn(c)) continue;
                boolean expected = gatesOn(c).stream().allMatch(g -> g.expects(env));
                boolean present = ctx.getBeanNamesForType(c).length > 0;
                checked++;
                if (expected != present) {
                    wrong.add(c.getSimpleName() + (expected ? " MISSING (its gates " : " PRESENT (its gates ")
                            + gatesOn(c).stream().map(Gate::key).toList() + ")");
                }
            }
            assertThat(checked).as("the walk found the managed classes").isGreaterThan(150);
            assertThat(wrong).as("classes whose presence disagrees with their own gate").isEmpty();
        }

        @Test
        @DisplayName("M-BEAN-ARRIVAL: every @Bean method is realised exactly when its gate says so")
        void everyBeanMethodIsRealisedAsItsGateSays() {
            List<String> wrong = new ArrayList<>();
            int checked = 0;
            for (Method m : beanMethods()) {
                if (otherConditionOn(m.getDeclaringClass()) || hasOtherCondition(m)) continue;
                List<Gate> gates = new ArrayList<>(gatesOn(m.getDeclaringClass()));
                gateOf(m).ifPresent(gates::add);
                boolean expected = gates.stream().allMatch(g -> g.expects(env));
                boolean present = ctx.containsBean(beanName(m));
                checked++;
                if (expected != present) {
                    wrong.add(m.getDeclaringClass().getSimpleName() + "." + m.getName()
                            + (expected ? " MISSING" : " PRESENT") + " (gates " + gates.stream().map(Gate::key).toList() + ")");
                }
            }
            assertThat(checked).as("the walk found the @Bean methods").isGreaterThan(20);
            assertThat(wrong).as("@Bean methods whose presence disagrees with their gate").isEmpty();
        }

        @Test
        @DisplayName("M-SETTING-ARRIVES: no key under a bound prefix is declared and never consumed")
        void everyPropertiesTypeBindsWithNoUnroutedKey() throws IOException {
            Set<String> readElsewhere = keysReadOutsideRecords();
            Map<String, List<String>> unrouted = new TreeMap<>();
            int bound = 0;
            for (var jc : production()) {
                Class<?> c = jc.reflect();
                ConfigurationProperties cp = c.getAnnotation(ConfigurationProperties.class);
                if (cp == null) continue;
                String prefix = cp.prefix().isEmpty() ? cp.value() : cp.prefix();
                bound++;
                try {
                    Binder.get(env).bind(prefix, Bindable.of(c), new NoUnboundElementsBindHandler(BindHandler.DEFAULT));
                } catch (RuntimeException e) {
                    // The handler's exception arrives wrapped in a BindException when the unbound
                    // key sits under a nested record; walk the cause chain for it.
                    UnboundConfigurationPropertiesException unbound = null;
                    for (Throwable t = e; t != null; t = t.getCause()) {
                        if (t instanceof UnboundConfigurationPropertiesException u) { unbound = u; break; }
                    }
                    if (unbound != null) {
                        List<String> keys = unbound.getUnboundProperties().stream()
                                .map(p -> p.getName().toString())
                                .filter(k -> !readElsewhere.contains(k))
                                .sorted().toList();
                        if (!keys.isEmpty()) unrouted.put(c.getSimpleName() + " (" + prefix + ")", keys);
                    } else {
                        // A binding failure other than "unbound" is a defect of its own: name its root.
                        Throwable root = e;
                        while (root.getCause() != null) root = root.getCause();
                        unrouted.put(c.getSimpleName() + " (" + prefix + ") FAILED TO BIND", List.of(root.toString()));
                    }
                }
            }
            assertThat(bound).as("the walk found the properties types").isGreaterThan(30);
            assertThat(unrouted).as("keys declared under a bound prefix that nothing consumes").isEmpty();
        }

        /** Keys named by an {@code @Value} placeholder, an {@code Environment} read, or a
         *  {@code @ConditionalOnProperty} gate anywhere in main: consumed, just not by the record. */
        static Set<String> keysReadOutsideRecords() throws IOException {
            Set<String> keys = new HashSet<>();
            Pattern placeholder = Pattern.compile("\\$\\{([a-z][a-z0-9.\\-]*)");
            Pattern envRead = Pattern.compile("getProperty\\(\\s*\"([a-z][a-z0-9.\\-]*)\"");
            // A key a bean is GATED on is consumed too: @ConditionalOnProperty(name = "...") / ("...")
            Pattern gateRead = Pattern.compile("@ConditionalOnProperty\\((?:name\\s*=\\s*)?\"([a-z][a-z0-9.\\-]*)\"");
            try (Stream<Path> files = Files.walk(Path.of("src", "main", "java"))) {
                for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    String s = Files.readString(p, StandardCharsets.UTF_8);
                    for (Pattern pat : List.of(placeholder, envRead, gateRead)) {
                        Matcher m = pat.matcher(s);
                        while (m.find()) keys.add(m.group(1).toLowerCase(Locale.ROOT));
                    }
                }
            }
            return keys;
        }
    }

    /** Exactly the configuration of ModelsControllerTest and CoreDecidesByDefaultTest: the shipped
     *  default context the estate already holds. No properties, no imports, no mocks, so the cache
     *  key matches and no context is created for this harness. */
    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @ActiveProfiles("test")
    class ShippedDefaults extends Arrival {

        @Test
        @DisplayName("M-BEAN-ARRIVAL: every gate is reached by one of the two contexts, or named as unproven with its reason")
        void everyGateIsProvenSomewhereOrNamed() {
            Set<String> gates = new TreeSet<>();
            for (Class<?> c : managedClasses()) gatesOn(c).forEach(g -> gates.add(g.key()));
            for (Method m : beanMethods()) gateOf(m).ifPresent(g -> gates.add(g.key()));
            // A gate is proven when some context's environment satisfies it: the shipped one, or
            // the shipped one with FLAGS_ON laid over it.
            Set<String> unproven = new TreeSet<>();
            for (String key : gates) {
                String prop = key.substring(0, key.indexOf('='));
                String want = key.substring(key.indexOf('=') + 1);
                String shipped = env.getProperty(prop);
                String flagged = FLAGS_ON.getOrDefault(prop, shipped);
                boolean provenShipped = shipped != null ? shipped.equalsIgnoreCase(want) : false;
                boolean provenFlagged = flagged != null && flagged.equalsIgnoreCase(want);
                // matchIfMissing gates are proven by the shipped context leaving the key unset
                boolean provenByAbsence = shipped == null && gatesWithMatchIfMissing().contains(key);
                if (!provenShipped && !provenFlagged && !provenByAbsence) unproven.add(key);
            }
            assertThat(gates).as("the walk found the gates").hasSizeGreaterThan(8);
            assertThat(unproven)
                    .as("gates no context here reaches must be NAMED with the test that does; silence is the failure")
                    .isEqualTo(UNPROVEN_HERE.keySet());
        }

        static Set<String> gatesWithMatchIfMissing() {
            Set<String> out = new HashSet<>();
            for (Class<?> c : managedClasses()) {
                gatesOn(c).stream().filter(Gate::matchIfMissing).forEach(g -> out.add(g.key()));
            }
            for (Method m : beanMethods()) gateOf(m).filter(Gate::matchIfMissing).ifPresent(g -> out.add(g.key()));
            return out;
        }
    }

    /** Exactly BanditStateApiTest's configuration: the bandit-on context the estate already holds. */
    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {"pointsman.test.context-fork=bandit-state", "pointsman.bandit.enabled=true"})
    @ActiveProfiles("test")
    class FlagsOn extends Arrival { }
}
