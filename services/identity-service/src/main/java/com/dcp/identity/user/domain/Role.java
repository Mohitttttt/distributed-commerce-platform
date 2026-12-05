package com.dcp.identity.user.domain;

import java.util.Locale;
import java.util.Optional;

/** Roles a user may hold (PROJECT_SPEC.md §4.2). {@code SERVICE} exists only in service tokens. */
public enum Role {
    CUSTOMER,
    ADMIN;

    public static Optional<Role> parse(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String normalised = value.trim().toUpperCase(Locale.ROOT);
        for (Role role : values()) {
            if (role.name().equals(normalised)) {
                return Optional.of(role);
            }
        }
        return Optional.empty();
    }
}
