package com.dcp.messaging.outbox;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.UUID;

/** UUIDv7 message ids (RFC 9562 §5.7), time-ordered like every application id (AGENTS.md). */
final class MessageIds {

    private static final SecureRandom RANDOM = new SecureRandom();

    private MessageIds() {
    }

    static UUID next(Clock clock) {
        long millis = clock.millis();
        long mostSignificant = (millis << 16) | 0x7000L | RANDOM.nextInt(1 << 12);
        long leastSignificant = (RANDOM.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
        return new UUID(mostSignificant, leastSignificant);
    }
}
