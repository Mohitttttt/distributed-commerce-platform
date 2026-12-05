package com.dcp.identity.user.domain;

import java.util.Locale;

/** Normalisation applied before every lookup and insert, matching the database CHECK constraint. */
public final class EmailAddress {

    private EmailAddress() {
    }

    public static String normalise(String email) {
        return email == null ? null : email.strip().toLowerCase(Locale.ROOT);
    }
}
