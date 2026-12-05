package com.dcp.web.id;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.UUID;

/**
 * Time-ordered UUID version 7 (RFC 9562 §5.7): 48-bit Unix millisecond timestamp, version and
 * variant bits, and 74 random bits. Application-generated IDs (AGENTS.md) sort by creation time,
 * which keeps B-tree inserts local.
 */
public final class UuidV7 {

    private static final SecureRandom RANDOM = new SecureRandom();

    private UuidV7() {
    }

    public static UUID generate(Clock clock) {
        long millis = clock.millis();
        long randA = RANDOM.nextInt(1 << 12);
        long randB = RANDOM.nextLong();
        long mostSignificant = (millis << 16) | 0x7000L | randA;
        long leastSignificant = (randB & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
        return new UUID(mostSignificant, leastSignificant);
    }
}
