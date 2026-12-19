package com.github.peacockxt.infrastructure.constants;

/**
 * Canonical WebSocket / RabbitMQ realtime event names emitted across services.
 */
public enum RealtimeEvent {

    // TEAM
    CREATE_TEAM("CREATE_TEAM"),
    UPDATE_TEAM("UPDATE_TEAM"),
    DELETE_TEAM("DELETE_TEAM"),

    // CHANNEL
    CREATE_CHANNEL("CREATE_CHANNEL"),
    UPDATE_CHANNEL("UPDATE_CHANNEL"),
    DELETE_CHANNEL("DELETE_CHANNEL"),

    // MESSAGE (CHANNEL)
    CREATE_MESSAGE("CREATE_MESSAGE"),
    UPDATE_MESSAGE("UPDATE_MESSAGE"),
    DELETE_MESSAGE("DELETE_MESSAGE"),

    // DIRECT MESSAGE (PRIVATE SESSION)
    CREATE_PRIVATE_MESSAGE("CREATE_PRIVATE_MESSAGE"),
    UPDATE_PRIVATE_MESSAGE("UPDATE_PRIVATE_MESSAGE"),
    DELETED_PRIVATE_MESSAGE("DELETED_PRIVATE_MESSAGE"),

    // POST
    CREATE_POST("CREATE_POST"),
    UPDATE_POST("UPDATE_POST"),
    DELETE_POST("DELETE_POST"),

    // COMMENT
    CREATE_COMMENT("CREATE_COMMENT"),
    UPDATE_COMMENT("UPDATE_COMMENT"),
    DELETE_COMMENT("DELETE_COMMENT"),

    // EVENT
    CREATE_EVENT("CREATE_EVENT"),
    DELETE_EVENT("DELETE_EVENT"),

    // EMOJI
    CREATE_EMOJI("CREATE_EMOJI"),
    DELETE_EMOJI("DELETE_EMOJI");

    private final String eventName;

    RealtimeEvent(String eventName) {
        this.eventName = eventName;
    }

    public String getEventName() {
        return eventName;
    }
}
