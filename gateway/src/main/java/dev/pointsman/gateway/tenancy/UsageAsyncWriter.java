package dev.pointsman.gateway.tenancy;

import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/** Legacy best-effort delivery when the durable journal is explicitly disabled. */
@Component
public class UsageAsyncWriter {
    private final UsageEventRepository repository;
    public UsageAsyncWriter(UsageEventRepository repository) { this.repository = repository; }
    @Async
    public void save(UsageEvent event) {
        try { repository.save(event); }
        catch (Exception failure) {
            org.slf4j.LoggerFactory.getLogger(UsageAsyncWriter.class)
                    .warn("Usage recording failed with journal disabled: {}", failure.getMessage());
        }
    }
}
