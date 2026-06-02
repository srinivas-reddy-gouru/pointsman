package io.illg.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GatewayApplicationTests {

    @LocalServerPort
    int port;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    TestRestTemplate restTemplate;

    @Test
    void contextLoads() {
        // Spring context must start without errors
    }

    @Test
    void actuatorHealthReturns200() throws Exception {
        // MockMvc is fine here — we're just checking the route exists and responds
        mockMvc.perform(get("/actuator/health"))
               .andExpect(status().isOk());
    }

    @Test
    @SuppressWarnings("unchecked")
    void threadInfoEndpointShowsVirtualThread() {
        // Must use a real HTTP call so the request is handled by a Tomcat virtual thread,
        // not the MockMvc test thread (which is always a platform thread).
        var response = restTemplate.getForObject(
                "http://localhost:" + port + "/internal/thread-info", Map.class);

        assertThat(response).isNotNull();
        assertThat(response.get("isVirtual")).isEqualTo(true);
    }
}
