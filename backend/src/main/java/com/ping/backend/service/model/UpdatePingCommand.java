package com.ping.backend.service.model;

public record UpdatePingCommand(
        boolean locationProvided,
        String locationText,
        boolean noteProvided,
        String note
) {

    public UpdatePingCommand {
        if (!locationProvided && locationText != null) {
            throw new IllegalArgumentException(
                    "locationText must be null when locationProvided is false"
            );
        }
        if (!noteProvided && note != null) {
            throw new IllegalArgumentException(
                    "note must be null when noteProvided is false"
            );
        }
    }

    public boolean hasAnyField() {
        return locationProvided || noteProvided;
    }

    public static UpdatePingCommand of(
            boolean locationProvided,
            String locationText,
            boolean noteProvided,
            String note
    ) {
        return new UpdatePingCommand(
                locationProvided,
                locationProvided ? locationText : null,
                noteProvided,
                noteProvided ? note : null
        );
    }

    public static UpdatePingCommand locationOnly(String locationText) {
        return new UpdatePingCommand(true, locationText, false, null);
    }

    public static UpdatePingCommand noteOnly(String note) {
        return new UpdatePingCommand(false, null, true, note);
    }

    public static UpdatePingCommand both(String locationText, String note) {
        return new UpdatePingCommand(true, locationText, true, note);
    }

    public static UpdatePingCommand empty() {
        return new UpdatePingCommand(false, null, false, null);
    }
}
