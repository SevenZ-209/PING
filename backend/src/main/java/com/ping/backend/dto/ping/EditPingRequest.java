package com.ping.backend.dto.ping;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.ping.backend.serialization.StrictJsonRequest;
import com.ping.backend.serialization.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class EditPingRequest implements StrictJsonRequest {

    private boolean locationProvided;
    private String locationText;
    private boolean noteProvided;
    private String note;

    @JsonIgnore
    public boolean isLocationProvided() {
        return locationProvided;
    }

    public String getLocationText() {
        return locationText;
    }

    @JsonSetter("locationText")
    @JsonDeserialize(using = StrictStringDeserializer.class)
    public void setLocationText(String locationText) {
        this.locationProvided = true;
        this.locationText = locationText;
    }

    @JsonIgnore
    public boolean isNoteProvided() {
        return noteProvided;
    }

    public String getNote() {
        return note;
    }

    @JsonSetter("note")
    @JsonDeserialize(using = StrictStringDeserializer.class)
    public void setNote(String note) {
        this.noteProvided = true;
        this.note = note;
    }
}
