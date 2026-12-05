package com.dcp.identity.auth.persistence;

public enum LoginOutcome {
    SUCCESS,
    BAD_CREDENTIALS,
    UNKNOWN_USER,
    LOCKED,
    DISABLED,
    THROTTLED
}
