package dev.pointsman.gateway.control;

import dev.pointsman.gateway.identity.AuthRedis;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** {@code control.changed}: the registry publisher's shape for the control-plane snapshots (M-1). */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class ControlChangePublisher {

    public static final String CHANNEL = "control.changed";
    private static final Logger log = LoggerFactory.getLogger(ControlChangePublisher.class);

    private final AuthRedis redis;

    public ControlChangePublisher(AuthRedis redis) {
        this.redis = redis;
    }

    /** Publish the committed version. Called from an after-commit callback, never inside the write. */
    public void publish(long version) {
        redis.publish(CHANNEL, Long.toString(version));
        log.info("control.changed published (version {})", version);
    }
}
