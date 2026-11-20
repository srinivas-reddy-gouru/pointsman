package dev.pointsman.gateway.ratelimit;

/** Lets a prototype in another package reuse the disposable-Redis base and reach its container's address. */
public abstract class AbstractRedisStrategyTestAccess extends AbstractRedisStrategyTest {

    protected static String host() {
        return REDIS.getHost();
    }

    protected static int port() {
        return REDIS.getMappedPort(6379);
    }
}
