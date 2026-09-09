package dev.pointsman.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FLAG COMBINATIONS THAT CANNOT START A CONTEXT, caught without starting one.
 *
 * <p><b>The defect this exists for.</b> The load-test ladder's leanest rung set
 * {@code pointsman.redis.enabled=false} to measure a gateway without limits. That combination
 * cannot boot: {@code RedisProperties} is published by {@code @EnableConfigurationProperties} on
 * {@code RedisConfig}, which is conditional on that same flag, while
 * {@code CacheBackendConfig.cacheRedisClient(RedisProperties)} is conditional only on
 * {@code pointsman.cache.vector-backend=redis} - the shipped default. Turning Redis off removes a
 * bean the cache graph requires, so the context fails whatever {@code pointsman.cache.enabled}
 * says. Nothing caught it. It surfaced as a benchmark dying in a health-check timeout ninety
 * seconds into a run, which is the most expensive place to learn it.
 *
 * <h2>Why this shape and not a context matrix</h2>
 * Five flags is thirty-two combinations, and a {@code @SpringBootTest} per combination would add
 * thirty-two context boots to a suite whose wall time is a function of that number (141 today).
 * This test starts NO context. It reads the {@code @ConditionalOnProperty} annotations that decide
 * bean availability, works out which beans each combination publishes, and checks that every bean
 * a combination publishes can have its REQUIRED constructor parameters satisfied by that same
 * combination. That is precisely the implication the defect violated, and it is arithmetic over
 * annotations rather than a Spring lifecycle.
 *
 * <h2>What it covers</h2>
 * <ul>
 *   <li>Beans declared in the {@code cache} and {@code redis} packages, whether by {@code @Bean}
 *       method, {@code @Component} class, or {@code @EnableConfigurationProperties}.</li>
 *   <li>Class-level and method-level {@code @ConditionalOnProperty}, including
 *       {@code matchIfMissing}, so a default counts as present.</li>
 *   <li>Every combination of the five documented flags, not a sampled few.</li>
 * </ul>
 *
 * <h2>What it does NOT cover, stated so nobody reads it as more than it is</h2>
 * <ul>
 *   <li>Beans outside those two packages, and Spring Boot's own auto-configuration.</li>
 *   <li>Conditions other than {@code @ConditionalOnProperty}: {@code @ConditionalOnBean},
 *       {@code @ConditionalOnMissingBean} and {@code @Profile} are invisible here.</li>
 *   <li>Anything that constructs successfully and then fails in USE. A context that starts is not
 *       a gateway that works; this only says the graph can be built.</li>
 *   <li>Optional injection points ({@code ObjectProvider}, {@code Optional}) are deliberately
 *       skipped: absence is legal there by construction, which is how most of this codebase's
 *       flags are meant to be consumed.</li>
 * </ul>
 */
class FlagCombinationGuardTest {

    /** The five flags the harness and the docs let an operator set, with their legal values. */
    private static final Map<String, List<String>> FLAGS = Map.of(
            "pointsman.redis.enabled", List.of("true", "false"),
            "pointsman.cache.enabled", List.of("true", "false"),
            "pointsman.cache.vector-backend", List.of("redis", "memory"),
            "pointsman.auth.require-virtual-key", List.of("true", "false"),
            "pointsman.guardrails.enabled", List.of("true", "false"));

    private static final List<String> PACKAGES =
            List.of("dev.pointsman.gateway.cache", "dev.pointsman.gateway.redis");

    /**
     * Combinations known to be unbootable, each with the reason. This list is the POINT of the
     * test, not an exemption from it: a combination may only sit here while something refuses it
     * before a JVM starts, and the test fails if the list stops matching reality in EITHER
     * direction - a new break appears, or a listed one is fixed and the entry goes stale.
     *
     * <p>{@code redis.enabled=false} with {@code vector-backend=redis} is refused up front by
     * {@code load-test/run-gateways.sh} and documented in {@code load-test/README.md}. The fix, if
     * it is ever wanted, is to make the redis-backed cache beans conditional on BOTH properties;
     * until then this is a known hole with a guard in front of it rather than a surprise.
     */
    private static final Set<String> KNOWN_UNBOOTABLE = Set.of(
            "CacheBackendConfig.cacheRedisClient (pointsman.cache.vector-backend=redis) needs "
                    + "RedisProperties, published only under pointsman.redis.enabled=true");

    /** A bean the graph can publish, and the condition under which it exists. */
    private record Publisher(Class<?> type, String where, List<Condition> conditions) { }

    /** A bean some other bean REQUIRES, and the condition under which it is asked for. */
    private record Requirement(Class<?> type, String where, List<Condition> conditions) { }

    private record Condition(String property, String value, boolean matchIfMissing) {
        boolean holds(Map<String, String> combination) {
            String actual = combination.get(property);
            if (actual == null) {
                return matchIfMissing;   // the flag is not one we vary: its default decides
            }
            return value == null ? Boolean.parseBoolean(actual) : value.equals(actual);
        }
    }

    @Test
    @DisplayName("no combination of the documented flags asks for a bean it does not publish")
    void everyCombinationCanBuildTheBeansItPublishes() throws Exception {
        List<Publisher> publishers = new ArrayList<>();
        List<Requirement> requirements = new ArrayList<>();
        for (Class<?> type : configurationClasses()) {
            collect(type, publishers, requirements);
        }
        assertThat(publishers).as("the scan found no beans at all, so this test proves nothing")
                .isNotEmpty();

        Set<String> broken = new TreeSet<>();
        for (Map<String, String> combination : combinations()) {
            for (Requirement requirement : requirements) {
                if (!active(requirement.conditions(), combination)) {
                    continue;   // this consumer does not exist in this combination
                }
                boolean satisfiable = publishers.stream()
                        .filter(p -> requirement.type().isAssignableFrom(p.type()))
                        .anyMatch(p -> active(p.conditions(), combination));
                boolean knownToUs = publishers.stream()
                        .anyMatch(p -> requirement.type().isAssignableFrom(p.type()));
                if (knownToUs && !satisfiable) {
                    broken.add(describe(requirement, publishers));
                }
            }
        }

        // `broken` is already keyed by the RULE (consumer, type, producer condition) rather than by
        // combination, so one inconsistency is one line however many of the thirty-two it spoils.
        assertThat(broken)
                .as("""
                    A documented flag combination cannot start a context.

                    Each line is the pair of flags that conflict: a bean exists under the first and
                    requires a bean that only exists under the second. Either make the consumer
                    conditional on both, or add the pair to KNOWN_UNBOOTABLE with a guard that
                    refuses it before a JVM starts.

                    Full detail:
                    %s""".formatted(String.join("\n", broken)))
                .isEqualTo(new TreeSet<>(KNOWN_UNBOOTABLE));
    }

    @Test
    @DisplayName("a known-unbootable entry that has been fixed must be removed, not left to rot")
    void theKnownListDoesNotOutliveItsReason() throws Exception {
        // The assertion above is an equality, so a fixed break fails it too. This test exists to
        // say WHY that failure is a good one, in the place someone will read when it happens: the
        // list is a record of live holes, and an entry that no longer reproduces is a false claim
        // about the system exactly like the flag list this benchmark work already had to correct.
        assertThat(KNOWN_UNBOOTABLE)
                .as("every entry must name the consumer, the bean and the producing condition")
                .allSatisfy(entry -> assertThat(entry).contains("needs").contains("published only under"));
    }

    // -- scanning -------------------------------------------------------------

    /**
     * Every configuration and component class in those packages, read off the compiled classes.
     *
     * <p><b>Not Spring's scanner, and the reason is the whole test.</b>
     * {@code ClassPathScanningCandidateComponentProvider} evaluates {@code @Conditional} while it
     * scans, against the ambient environment. With no properties set that silently EXCLUDED
     * {@code RedisConfig} - the class conditional on {@code pointsman.redis.enabled} - which is
     * exactly the class publishing the bean the defect is missing. The first version of this test
     * passed for that reason: it could not see the producer, so it decided the requirement was
     * somebody else's and skipped it. A test that inspects conditions must not use a scanner that
     * applies them.
     */
    private List<Class<?>> configurationClasses() throws Exception {
        Path classes = Path.of("target", "classes");
        assertThat(Files.isDirectory(classes))
                .as("compiled classes not found at %s; this test reads bytecode, not sources",
                        classes.toAbsolutePath())
                .isTrue();
        List<Class<?>> found = new ArrayList<>();
        for (String pkg : PACKAGES) {
            Path dir = classes.resolve(pkg.replace('.', '/'));
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (var walk = Files.walk(dir)) {
                for (Path file : walk.filter(f -> f.toString().endsWith(".class")).toList()) {
                    String name = classes.relativize(file).toString()
                            .replace(java.io.File.separatorChar, '.')
                            .replaceAll("\\.class$", "");
                    if (name.contains("$")) {
                        continue;   // nested and synthetic classes declare no beans of their own
                    }
                    Class<?> type = Class.forName(name);
                    if (type.isAnnotationPresent(org.springframework.context.annotation.Configuration.class)
                            || type.isAnnotationPresent(Component.class)) {
                        found.add(type);
                    }
                }
            }
        }
        return found;
    }

    private void collect(Class<?> type, List<Publisher> publishers, List<Requirement> requirements) {
        List<Condition> classConditions = conditionsOn(type.getAnnotationsByType(ConditionalOnProperty.class));

        // @EnableConfigurationProperties publishes those types under the class's own condition.
        EnableConfigurationProperties props = type.getAnnotation(EnableConfigurationProperties.class);
        if (props != null) {
            for (Class<?> published : props.value()) {
                publishers.add(new Publisher(published, type.getSimpleName() + " @EnableConfigurationProperties",
                        classConditions));
            }
        }

        // A @Component IS a bean, and its constructor parameters are requirements.
        if (type.isAnnotationPresent(Component.class)) {
            publishers.add(new Publisher(type, type.getSimpleName(), classConditions));
            for (Constructor<?> ctor : type.getDeclaredConstructors()) {
                if (ctor.getParameterCount() > 0) {
                    addRequirements(ctor.getParameters(), type.getSimpleName() + " constructor",
                            classConditions, requirements);
                    break;   // the injected constructor; extras are fixtures' business
                }
            }
        }

        for (Method method : type.getDeclaredMethods()) {
            if (!method.isAnnotationPresent(Bean.class)) {
                continue;
            }
            List<Condition> beanConditions = new ArrayList<>(classConditions);
            beanConditions.addAll(conditionsOn(method.getAnnotationsByType(ConditionalOnProperty.class)));
            publishers.add(new Publisher(method.getReturnType(),
                    type.getSimpleName() + "." + method.getName(), beanConditions));
            addRequirements(method.getParameters(),
                    type.getSimpleName() + "." + method.getName(), beanConditions, requirements);
        }
    }

    private void addRequirements(Parameter[] parameters, String where, List<Condition> conditions,
                                 List<Requirement> requirements) {
        for (Parameter parameter : parameters) {
            Class<?> type = parameter.getType();
            // Optional injection is legal absence, which is how a flag is SUPPOSED to be consumed.
            if (ObjectProvider.class.isAssignableFrom(type) || Optional.class.isAssignableFrom(type)
                    || type.isPrimitive() || type == String.class) {
                continue;
            }
            requirements.add(new Requirement(type, where, conditions));
        }
    }

    /**
     * {@code @ConditionalOnProperty} is REPEATABLE, and reading only the first one is the same
     * blind spot this test exists to remove: a bean guarded by two properties would be treated as
     * guarded by one, and the combination that breaks it would look satisfiable. All of them, and
     * all names within each, must hold together.
     */
    private List<Condition> conditionsOn(ConditionalOnProperty... annotations) {
        List<Condition> conditions = new ArrayList<>();
        for (ConditionalOnProperty annotation : annotations) {
            if (annotation == null) {
                continue;
            }
            List<String> names = new ArrayList<>(List.of(annotation.name()));
            names.addAll(List.of(annotation.value()));
            for (String name : names) {
                String property = annotation.prefix().isEmpty() ? name : annotation.prefix() + "." + name;
                conditions.add(new Condition(property,
                        annotation.havingValue().isEmpty() ? null : annotation.havingValue(),
                        annotation.matchIfMissing()));
            }
        }
        return conditions;
    }

    private boolean active(List<Condition> conditions, Map<String, String> combination) {
        return conditions.stream().allMatch(c -> c.holds(combination));
    }

    // -- the combination space ------------------------------------------------

    private List<Map<String, String>> combinations() {
        List<Map<String, String>> all = new ArrayList<>();
        all.add(new LinkedHashMap<>());
        for (var entry : new TreeSet<>(FLAGS.keySet())) {
            List<Map<String, String>> next = new ArrayList<>();
            for (Map<String, String> so_far : all) {
                for (String value : FLAGS.get(entry)) {
                    Map<String, String> extended = new LinkedHashMap<>(so_far);
                    extended.put(entry, value);
                    next.add(extended);
                }
            }
            all = next;
        }
        return all;
    }

    /**
     * One line per INCONSISTENT RULE, not per combination it spoils: who needs what, under which
     * condition each side exists. Keyed this way, a single missing implication reads as one finding
     * however many of the thirty-two combinations it happens to break.
     */
    private String describe(Requirement requirement, List<Publisher> publishers) {
        String consumer = requirement.conditions().isEmpty()
                ? "always present" : render(requirement.conditions());
        String producer = publishers.stream()
                .filter(p -> requirement.type().isAssignableFrom(p.type()))
                .map(p -> render(p.conditions()))
                .distinct().reduce((a, b) -> a + " or " + b).orElse("nothing");
        return requirement.where() + " (" + consumer + ") needs "
                + requirement.type().getSimpleName() + ", published only under " + producer;
    }

    private String render(List<Condition> conditions) {
        if (conditions.isEmpty()) {
            return "always present";
        }
        Set<String> parts = new LinkedHashSet<>();
        for (Condition c : conditions) {
            parts.add(c.property() + "=" + (c.value() == null ? "true" : c.value()));
        }
        return String.join(" and ", parts);
    }
}
