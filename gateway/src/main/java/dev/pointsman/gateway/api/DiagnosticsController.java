package dev.pointsman.gateway.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Internal diagnostic endpoints — not part of the public API surface.
 *
 * <p>Accessible at {@code /internal/**} and intended for operators and CI checks.
 * These endpoints are open (no authentication) in the current security config;
 * they will be restricted to internal network traffic in production deployments.
 */
@RestController
@RequestMapping("/internal")
public class DiagnosticsController {

    /**
     * Returns metadata about the thread handling this request.
     *
     * <p>Primary use: verify that Java 21 virtual threads are active
     * ({@code "isVirtual": true}). If {@code isVirtual} is {@code false},
     * check that {@code spring.threads.virtual.enabled=true} is set and that
     * the JVM is Java 21+.
     *
     * @return map with keys {@code name}, {@code isVirtual}, {@code threadId}, {@code state}
     */
    @GetMapping("/thread-info")
    public Map<String, Object> threadInfo() {
        Thread current = Thread.currentThread();
        return Map.of(
            "name", current.getName(),
            "isVirtual", current.isVirtual(),
            "threadId", current.threadId(),
            "state", current.getState().name()
        );
    }
}
