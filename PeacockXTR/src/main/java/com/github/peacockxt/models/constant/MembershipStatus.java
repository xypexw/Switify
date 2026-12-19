package com.github.peacockxt.models.constant;

/**
 * Canonical membership lifecycle statuses stored in DB and Redis cache.
 */
public enum MembershipStatus {

    ACTIVE("ACTIVE"),
    PENDING("PENDING"),
    DELETED("DELETED");

    private final String value;

    MembershipStatus(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    public boolean matches(String status) {
        return status != null && value.equalsIgnoreCase(status.trim());
    }

    public static boolean isActive(String status) {
        return ACTIVE.matches(status);
    }

    public static boolean isPending(String status) {
        return PENDING.matches(status);
    }

    public static boolean isDeleted(String status) {
        return DELETED.matches(status);
    }
}
