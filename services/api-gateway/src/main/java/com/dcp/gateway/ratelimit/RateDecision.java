package com.dcp.gateway.ratelimit;

import java.time.Duration;

/** Result of taking one token; {@code retryAfter} is meaningful only when refused. */
public record RateDecision(boolean allowed, Duration retryAfter) {

    public static final RateDecision ALLOWED = new RateDecision(true, Duration.ZERO);

    public static RateDecision refused(Duration retryAfter) {
        return new RateDecision(false, retryAfter.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1)
                : retryAfter);
    }
}
