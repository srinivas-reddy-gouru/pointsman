package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.core.limit.LimitAttribute;
import dev.pointsman.gateway.tenancy.AdminException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The rules door and the ONE attribute whose value set is closed. A rule naming an endpoint the
 * gateway does not serve would be stored and never match - the defect that kept the attribute
 * off the surface, recreated one value at a time - so the wire refuses it, naming the menu.
 */
class LimitRuleWireTest {

    private static LimitRuleWire.CreateLimitRuleRequest ruleOn(Map<String, String> appliesWhen) {
        return new LimitRuleWire.CreateLimitRuleRequest(appliesWhen, List.of(), "requests",
                new BigDecimal("10"), new LimitRuleWire.WindowWire("rolling", 1, "minute", null, null, null),
                "block", null, null);
    }

    @Test
    @DisplayName("a rule naming an endpoint the gateway does not serve is refused at the door, with the served set named")
    void anUnservedEndpointIsRefused() {
        assertThatThrownBy(() -> ruleOn(Map.of("endpoint", "/v1/completions")).toDraft())
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("/v1/completions")
                .hasMessageContaining("chat.completions")
                .hasMessageContaining("embeddings");
    }

    @Test
    @DisplayName("the two served endpoints are accepted, normalised to their wire spelling")
    void theServedEndpointsAreAccepted() {
        assertThat(ruleOn(Map.of("endpoint", "embeddings")).toDraft().appliesWhen())
                .containsEntry(LimitAttribute.ENDPOINT, "embeddings");
        assertThat(ruleOn(Map.of("endpoint", "Chat.Completions")).toDraft().appliesWhen())
                .as("case is not a second spelling: the engine matches by equality")
                .containsEntry(LimitAttribute.ENDPOINT, "chat.completions");
    }
}
