package dev.pointsman.gateway.api;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.UnknownMessageRoleException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** G07 (September 2026 review): the role vocabulary is checked at the door, before admission. */
class MessageRolesTest {

    private static ChatCompletionRequest with(ChatMessage... messages) {
        return new ChatCompletionRequest("m", List.of(messages), 64, null, false);
    }

    @Test
    @DisplayName("every known role passes, including developer, and a null role is tolerated")
    void knownRolesPass() {
        assertThatCode(() -> MessageRoles.validate(with(
                new ChatMessage("system", "a"), new ChatMessage("developer", "b"),
                new ChatMessage("user", "c"), new ChatMessage("assistant", "d"),
                new ChatMessage("tool", "e", List.of(), null, null, "call-1", "lookup"),
                new ChatMessage(null, "f"))))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("the contract's roles are lowercase and compared verbatim, as every consumer compares them")
    void aCapitalisedRoleIsUnknown() {
        assertThatThrownBy(() -> MessageRoles.validate(with(new ChatMessage("User", "g"))))
                .isInstanceOf(UnknownMessageRoleException.class).hasMessageContaining("'User'");
    }

    @Test
    @DisplayName("an unknown role is a 400 naming the role and its position, never a silent user turn")
    void anUnknownRoleIsRefusedByName() {
        assertThatThrownBy(() -> MessageRoles.validate(with(
                new ChatMessage("user", "hello"), new ChatMessage("narrator", "once upon a time"))))
                .isInstanceOf(UnknownMessageRoleException.class)
                .hasMessageContaining("narrator").hasMessageContaining("messages[1]")
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(
                        ((UnknownMessageRoleException) e).getHttpStatus()).isEqualTo(400));
    }
}
