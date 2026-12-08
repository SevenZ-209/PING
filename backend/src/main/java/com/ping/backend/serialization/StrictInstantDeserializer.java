package com.ping.backend.serialization;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

public class StrictInstantDeserializer extends ValueDeserializer<Instant> {

    @Override
    public Instant deserialize(
            JsonParser parser,
            DeserializationContext context
    ) {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return context.reportInputMismatch(
                    Instant.class,
                    "Expected an ISO-8601 timestamp string"
            );
        }
        String raw = parser.getString();
        try {
            return OffsetDateTime.parse(raw).toInstant();
        } catch (DateTimeParseException exception) {
            return context.reportInputMismatch(
                    Instant.class,
                    "Expected a valid ISO-8601 timestamp string"
            );
        }
    }
}
