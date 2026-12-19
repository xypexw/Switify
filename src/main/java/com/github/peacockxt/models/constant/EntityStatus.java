package com.github.peacockxt.models.constant;

/**
 * Canonical lifecycle statuses shared across domain entities (Channel, Comment, DirectMessage,
 * Event, Message, Post, PrivateSession, Team, CustomEmoji), backed by String column values.
 */
public enum EntityStatus {

    DEFAULT("DEFAULT"),
    EDITED("EDITED"),
    UPDATED("UPDATED"),
    DELETED("DELETED");

    private final String value;

    EntityStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    public boolean matches(String status) {
        return value.equals(status);
    }
}
