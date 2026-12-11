package com.jindal.portal.security;

public enum PortalRole {
    USER("ROLE_USER"),
    USER_ADMIN("ROLE_SUPERADMIN"),
    HOD_APPROVER("ROLE_HOD_APPROVER"),
    HELPDESK("ROLE_HELPDESK");

    private final String databaseName;

    PortalRole(String databaseName) {
        this.databaseName = databaseName;
    }

    public String databaseName() {
        return databaseName;
    }

    public static PortalRole fromDatabaseName(String value) {
        for (PortalRole role : values()) {
            if (role.databaseName.equals(value)) {
                return role;
            }
        }
        return null;
    }
}
