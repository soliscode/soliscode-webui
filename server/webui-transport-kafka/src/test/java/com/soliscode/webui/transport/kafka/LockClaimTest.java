package com.soliscode.webui.transport.kafka;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The {@code swp.lock} claim wire codec: round-trips every kind, and rejects malformed bytes as null. */
class LockClaimTest {

    @Test
    void roundTripsEveryKind() {
        for (final LockClaim.Kind kind : LockClaim.Kind.values()) {
            final LockClaim claim = new LockClaim("host-abc123-7", kind, 4_294_967_296L);
            final LockClaim decoded = LockClaim.decode(claim.encode());
            assertEquals(claim, decoded, "round-trip " + kind);
        }
    }

    @Test
    void preservesMemberIdsWithMultiByteCharacters() {
        final LockClaim claim = new LockClaim("hôst-ünïcodé", LockClaim.Kind.RENEW, 0L);
        assertEquals(claim, LockClaim.decode(claim.encode()));
    }

    @Test
    void decodesMalformedBytesAsNull() {
        assertNull(LockClaim.decode(null));
        assertNull(LockClaim.decode(new byte[0]));
        assertNull(LockClaim.decode(new byte[]{0, 0, 0}), "shorter than the header");
        final byte[] badKind = new LockClaim("m", LockClaim.Kind.ACQUIRE, 0L).encode();
        badKind[0] = 99; // unknown kind ordinal
        assertNull(LockClaim.decode(badKind));
    }
}
