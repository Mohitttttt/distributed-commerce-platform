package com.dcp.identity.throttle;

import java.time.Duration;

/** Outcome of one throttle check; {@code retryAfter} is meaningful only when not allowed. */
public record ThrottleDecision(boolean allowed, Duration retryAfter) {

    public static final ThrottleDecision ALLOWED = new ThrottleDecision(true, Duration.ZERO);

    public static ThrottleDecision rejected(Duration retryAfter) {
        Duration atLeastOneSecond = retryAfter.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : retryAfter;
        return new ThrottleDecision(false, atLeastOneSecond);
    }
}
