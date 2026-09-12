package dev.pointsman.gateway.api;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.UnknownMessageRoleException;

import java.util.List;

/**
 * The message-role vocabulary, checked at the door (September 2026 review, G07). {@code system}
 * and {@code developer} are instructions; {@code user}, {@code assistant} and {@code tool} are the
 * turns. A null role is tolerated and read as a user turn (review slice 3's ruling); a role that
 * is none of these is refused with a 400 naming it and its index, before admission, so nothing
 * downstream ever has to guess what it meant.
 */
public final class MessageRoles {

    public static final List<String> KNOWN = List.of("system", "developer", "user", "assistant", "tool");

    private MessageRoles() { }

    public static void validate(ChatCompletionRequest request) {
        if (request == null || request.messages() == null) {
            return;
        }
        List<ChatMessage> messages = request.messages();
        for (int i = 0; i < messages.size(); i++) {
            String role = messages.get(i).role();
            if (role != null && !KNOWN.contains(role)) {   // verbatim: the adapters compare it verbatim too
                throw new UnknownMessageRoleException(role, i);
            }
        }
    }
}
