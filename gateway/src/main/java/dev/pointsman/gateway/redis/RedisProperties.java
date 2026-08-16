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

    /** A single Redis endpoint. */
    public record Node(String host, int port, String password) {
        public Node {
            if (host == null || host.isBlank()) {
                host = "localhost";
            }
            if (port <= 0) {
                port = 6379;
            }
            if (password == null) {
                password = "";
            }
        }

        static Node defaults() {
            return new Node("localhost", 6379, "");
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
