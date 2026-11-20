package dev.pointsman.gateway.config;

import com.fasterxml.jackson.databind.Module;
import com.fasterxml.jackson.module.blackbird.BlackbirdModule;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers Jackson Blackbird on the auto-configured {@code ObjectMapper}: MethodHandle-based
 * property access generated at first use instead of per-call reflection - the SAME
 * serialization, faster, no behaviour change. Spring Boot's Jackson auto-configuration picks up
 * every {@link Module} bean (verified: no hand-built {@code @Bean ObjectMapper} exists in this
 * codebase, so the auto-configured mapper IS the one parsing every /v1 request and rendering
 * every response - the hot path this accelerates).
 *
 * <p><b>What it deliberately does NOT cover, stated so nobody assumes otherwise:</b> Spring AI's
 * row-backed {@code RestClient} converters ({@code DynamicChatModelCache} builds a raw
 * {@code RestClient.builder()}, whose converters carry their own default mapper) and the various
 * hand-built {@code new ObjectMapper()} instances on side paths (guardrail rules, entity JSON
 * columns, wire capture). Those stay reflection-based; folding them onto one accelerated mapper
 * is a separate, larger decision about sharing converter config across planes.
 *
 * <p>The wire-shape round-trip pin lives in {@code JacksonBlackbirdWireShapeTest}: the OpenAI
 * DTOs use explicit {@code @JsonProperty} names, record {@code @JsonCreator} read paths, and
 * that contract must survive the access-path swap byte-for-byte.
 */
@Configuration
public class JacksonConfig {

    @Bean
    Module blackbirdModule() {
        return new BlackbirdModule();
    }
}
