package dev.pointsman.gateway.security;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The gateway does not expose MCP; do not silently bundle unused transport servers. */
class RuntimeDependencySurfaceTest {
    @Test void unusedMcpServerIsAbsent() {
        assertThatThrownBy(() -> Class.forName("io.modelcontextprotocol.server.McpServer"))
                .isInstanceOf(ClassNotFoundException.class);
    }
    @Test void unusedMcpJsonAdapterIsAbsent() {
        assertThatThrownBy(() -> Class.forName("io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper"))
                .isInstanceOf(ClassNotFoundException.class);
    }
}
