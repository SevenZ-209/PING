package com.ping.backend.dto.social;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.serialization.StrictJsonRequest;
import jakarta.validation.constraints.NotNull;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record UpdateFriendListVisibilityRequest(
        @JsonDeserialize(using = StrictVisibilityDeserializer.class)
        @NotNull FriendListVisibility visibility
) implements StrictJsonRequest {

    static class StrictVisibilityDeserializer
            extends ValueDeserializer<FriendListVisibility> {

        @Override
        public FriendListVisibility deserialize(
                JsonParser parser,
                DeserializationContext context
        ) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(
                        FriendListVisibility.class,
                        "Expected a visibility JSON string"
                );
            }
            try {
                return FriendListVisibility.valueOf(parser.getString());
            } catch (IllegalArgumentException exception) {
                return context.reportInputMismatch(
                        FriendListVisibility.class,
                        "Expected a supported visibility value"
                );
            }
        }
    }
}
