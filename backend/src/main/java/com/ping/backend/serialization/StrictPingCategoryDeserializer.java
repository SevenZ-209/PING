package com.ping.backend.serialization;

import com.ping.backend.entity.PingCategory;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

public class StrictPingCategoryDeserializer extends ValueDeserializer<PingCategory> {

    @Override
    public PingCategory deserialize(
            JsonParser parser,
            DeserializationContext context
    ) {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return context.reportInputMismatch(
                    PingCategory.class,
                    "Expected a PingCategory JSON string"
            );
        }
        try {
            return PingCategory.valueOf(parser.getString());
        } catch (IllegalArgumentException exception) {
            return context.reportInputMismatch(
                    PingCategory.class,
                    "Unknown PingCategory value"
            );
        }
    }
}
