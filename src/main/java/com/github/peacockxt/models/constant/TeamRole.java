package com.github.peacockxt.models.constant;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Canonical membership roles within a team, backed by String values stored in DB and Redis cache.
 */
public enum TeamRole {

    OWNER("OWNER"),
    ADMIN("ADMIN"),
    LEADER("LEADER"),
    MEMBER("MEMBER"),
    READER("READER");

    private static final Set<String> ASSIGNABLE_VALUES = EnumSet.of(ADMIN, LEADER, MEMBER, READER)
            .stream()
            .map(TeamRole::getValue)
            .collect(Collectors.toUnmodifiableSet());

    private final String value;

    TeamRole(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    public boolean matches(String role) {
        return role != null && value.equalsIgnoreCase(role.trim());
    }

    public static boolean isTeamAdmin(String role) {
        return OWNER.matches(role) || ADMIN.matches(role);
    }

    public static boolean isAssignable(String role) {
        return role != null && ASSIGNABLE_VALUES.contains(role.trim().toUpperCase(Locale.ROOT));
    }

    public static String normalizeAssignable(String role) {
        if (!isAssignable(role)) {
            return null;
        }
        return role.trim().toUpperCase(Locale.ROOT);
    }
}
