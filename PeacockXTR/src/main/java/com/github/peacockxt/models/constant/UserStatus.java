package com.github.peacockxt.models.constant;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Canonical account statuses for User entities, backed by String column values.
 */
public enum UserStatus {

    ACTIVE("ACTIVE"),
    DEFAULT("DEFAULT"),
    INACTIVE("INACTIVE"),
    SUSPENDED("SUSPENDED"),
    BANNED("BANNED"),
    DELETED("DELETED");

    private static final Set<String> BLOCKED_VALUES = EnumSet.of(BANNED, DELETED, SUSPENDED, INACTIVE)
            .stream()
            .map(UserStatus::getValue)
            .collect(Collectors.toUnmodifiableSet());

    private final String value;

    UserStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    public boolean matchesIgnoreCase(String status) {
        return status != null && value.equalsIgnoreCase(status.trim());
    }

    public static boolean isBlocked(String status) {
        return status != null && BLOCKED_VALUES.contains(status.trim().toUpperCase(Locale.ROOT));
    }
}
