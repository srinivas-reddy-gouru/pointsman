package dev.pointsman.gateway.redis;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Redis settings for the two logical connection factories: the <b>cache</b> instance (auth L2 metadata)
 * and the <b>counter</b> instance (rate-limit counters). Configured by explicit host/port (never a URL).
 *
 * <p><b>Single-instance default:</b> both nodes default to {@code localhost:6379}, so one Redis works for
 * dev / test / single-node. Pointing the {@code counter} node at a second host is the F3 memory-isolation
 * hardening — a pure config flip, no code change. Logical DBs do NOT isolate memory (shared maxmemory +
 * eviction), so true isolation needs two instances.
 *
 * <p>{@code enabled} is the master switch: the H2 fast test suite sets it {@code false} so it needs no Redis.
 */
@ConfigurationProperties("pointsman.redis")
public record RedisProperties(boolean enabled, Node cache, Node counter, Pool pool) {

    public RedisProperties {
        if (cache == null) {
            cache = Node.defaults();
        }
        if (counter == null) {
            counter = Node.defaults();
        }
        if (pool == null) {
            pool = Pool.defaults();
        }
    }

    /**
     * A single Redis endpoint, and how long any one command against it may take.
     *
     * <p><b>Why the timeout lives here rather than once for the whole client.</b> Lettuce's default
     * command timeout is SIXTY SECONDS, and this configuration never overrode it, so every consumer
     * on the Spring Data path inherited it: the limits engine's reserve, cooldowns, the outbound
     * tallies, and the identity L2 lookup. All four are on the request path. A Redis that is alive
     * but hanging - the dangerous failure, and the one a dead-Redis fail-open path does not
     * address - therefore held a request for a minute.
     *
     * <p>The number is per endpoint rather than per consumer, deliberately. Per-consumer timeouts
     * would be more precisely honest, and they would also mean every consumer building its own
     * client configuration - which is the wiring surface that has already produced two components
     * silently running in the wrong mode. An endpoint is the smallest unit an operator actually
     * thinks about ("the counter store", "the cache store"), and both endpoints serve request-path
     * consumers, so both want a short budget anyway.
     *
     * <p>250ms is the default because the reserve script is single-digit milliseconds against a
     * healthy Redis, so this is twenty to fifty times headroom and still two hundred times faster
     * than what it replaces. The semantic cache's own L2 budget (50ms, set separately on its
     * Lettuce client) is the precedent this follows rather than a new posture. The COUNTER endpoint
     * ships at 1000ms in {@code application.yml} since v1 qualification (26 September 2026): a 280ms
     * counter-store stall timed out at 250ms and, through the breaker, refused ten seconds of capped
     * traffic ({@code CounterStallToleranceTest}).
     */
    public record Node(String host,
                       @org.springframework.boot.context.properties.bind.DefaultValue("6379") int port,
                       String password,
                       @org.springframework.boot.context.properties.bind.DefaultValue("250") long commandTimeoutMs,
                       String mode, String nodes) {
        public Node {
            // EXPLICIT, never auto-detected. A comma-separated host list could be sniffed and the
            // mode inferred, and that is exactly the silent-mode failure this codebase has spent
            // the week removing: an operator who typos a host list would get standalone behaviour
            // against a cluster, which works perfectly until a key moves to another shard. A mode
            // that is declared can be wrong loudly; a mode that is guessed is wrong quietly.
            if (mode == null || mode.isBlank()) {
                mode = "standalone";
            }
            mode = mode.trim().toLowerCase(java.util.Locale.ROOT);
            if (!mode.equals("standalone") && !mode.equals("cluster")) {
                throw new IllegalArgumentException(
                        "pointsman.redis.<endpoint>.mode must be 'standalone' or 'cluster', not '"
                                + mode + "'. Refusing to guess: a wrong mode against a cluster works "
                                + "until a key moves, and then fails as a MOVED nobody is handling.");
            }
            if (nodes == null) {
                nodes = "";
            }
            if (host == null || host.isBlank()) {
                host = "localhost";
            }
            // An EXPLICIT out-of-range value refuses; only an absent one takes the default (@DefaultValue). Until
            // 24 September 2026 a zero or negative deadline silently became 250 ms and a zero port 6379 - a
            // configuration nobody chose, on the store budgets depend on (v1 qualification Q01.02). Cluster mode
            // reads its seeds from `nodes` and never uses host/port, so the port is checked only when it is used.
            if (commandTimeoutMs < 1) {
                throw new IllegalArgumentException("pointsman.redis.<endpoint>.command-timeout-ms must be at least 1, was "
                        + commandTimeoutMs);
            }
            if (mode.equals("standalone") && (port < 1 || port > 65535)) {
                throw new IllegalArgumentException("pointsman.redis.<endpoint>.port must be 1-65535, was " + port);
            }
            if (port <= 0) {
                port = 6379;   // cluster mode: unused
            }
            if (password == null) {
                password = "";
            }
        }

        static Node defaults() {
            return new Node("localhost", 6379, "", 250, "standalone", "");
        }

        public boolean isCluster() {
            return "cluster".equals(mode);
        }

        /** The cluster seed list: {@code nodes} when given, else the single host/port. Seeds only -
         *  Lettuce discovers the rest of the topology from any reachable member. */
        public java.util.List<String> seeds() {
            if (nodes.isBlank()) {
                return java.util.List.of(host + ":" + port);
            }
            return java.util.Arrays.stream(nodes.split(","))
                    .map(String::trim).filter(n -> !n.isEmpty()).toList();
        }
    }

    /** Lettuce connection-pool bounds (commons-pool2). Every pool is bounded — no unbounded growth. */
    public record Pool(int maxActive, int maxIdle, int minIdle, long maxWaitMs) {
        public Pool {
            if (maxActive <= 0) {
                maxActive = 16;
            }
            if (maxIdle <= 0) {
                maxIdle = 8;
            }
            if (minIdle < 0) {
                minIdle = 0;
            }
            if (maxWaitMs <= 0) {
                maxWaitMs = 100;
            }
        }

        static Pool defaults() {
            return new Pool(16, 8, 0, 100);
        }
    }
}
