package com.goodspb.piji.coding.session;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/** Session ids, generated as Pi does. */
final class SessionIds {

    private static final SecureRandom RANDOM = new SecureRandom();

    private SessionIds() {}

    /** A UUIDv7: 48 bits of Unix milliseconds, then random bits, with the version and variant set. */
    static String sessionId(Instant now) {
        long millis = now.toEpochMilli() & 0xFFFF_FFFF_FFFFL;
        long high = (millis << 16) | 0x7000L | (RANDOM.nextInt() & 0x0FFFL);
        long low = (RANDOM.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
        return new UUID(high, low).toString();
    }
}
