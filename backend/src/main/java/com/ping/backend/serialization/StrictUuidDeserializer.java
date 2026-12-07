package com.ping.backend.serialization;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

import java.util.UUID;

public class StrictUuidDeserializer extends ValueDeserializer<UUID> {

    @Override
    public UUID deserialize(
            JsonParser parser,
            DeserializationContext context
    ) {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return context.reportInputMismatch(
                    UUID.class,
                    "Expected a UUID JSON string"
            );
        }

        String rawValue = parser.getString();
        try {
            UUID value = UUID.fromString(rawValue);
            if (!value.toString().equalsIgnoreCase(rawValue)) {
                return context.reportInputMismatch(
                        UUID.class,
                        "Expected a canonical UUID string"
                );
            }
            return value;
        } catch (IllegalArgumentException exception) {
            return context.reportInputMismatch(
                    UUID.class,
                    "Expected a canonical UUID string"
            );
        }
    }
}
