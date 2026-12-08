package com.ping.backend.serialization;

import com.ping.backend.entity.PingAudienceType;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

public class StrictPingAudienceTypeDeserializer extends ValueDeserializer<PingAudienceType> {

    @Override
    public PingAudienceType deserialize(
            JsonParser parser,
            DeserializationContext context
    ) {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return context.reportInputMismatch(
                    PingAudienceType.class,
                    "Expected a PingAudienceType JSON string"
            );
        }
        try {
            return PingAudienceType.valueOf(parser.getString());
        } catch (IllegalArgumentException exception) {
            return context.reportInputMismatch(
                    PingAudienceType.class,
                    "Unknown PingAudienceType value"
            );
        }
    }
}
