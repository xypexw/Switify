package com.github.peacockxt.models.constant;

import java.util.Locale;

/**
 * Canonical team access types controlling join behavior.
 * PUBLIC teams grant ACTIVE membership immediately on join;
 * PRIVATE teams place join requests in PENDING status awaiting ADMIN/OWNER approval.
 */
public enum TeamType {

    PUBLIC("PUBLIC"),
    PRIVATE("PRIVATE");

    private final String value;

    TeamType(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    public boolean matchesIgnoreCase(String type) {
        return type != null && value.equalsIgnoreCase(type.trim());
    }

    /**
     * Parses a team type string strictly (case-insensitive); returns null if invalid.
     */
    public static TeamType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (TeamType t : values()) {
            if (t.value.equals(normalized)) {
                return t;
            }
        }
        return null;
    }
}
