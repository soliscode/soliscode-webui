/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
    void kindCodesArePinned() {
        // The kind byte is on records already in swp.lock: these are the former ordinals, and must not move.
        assertEquals(3, LockClaim.Kind.values().length, "a new kind needs a new code pinned here");
        assertEquals(0, new LockClaim("m", LockClaim.Kind.ACQUIRE, 0L).encode()[0]);
        assertEquals(1, new LockClaim("m", LockClaim.Kind.RENEW, 0L).encode()[0]);
        assertEquals(2, new LockClaim("m", LockClaim.Kind.RELEASE, 0L).encode()[0]);
        final byte[] renew = new LockClaim("m", LockClaim.Kind.ACQUIRE, 0L).encode();
        renew[0] = 1;
        assertEquals(LockClaim.Kind.RENEW, LockClaim.decode(renew).kind());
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
        badKind[0] = 99; // unknown kind code
        assertNull(LockClaim.decode(badKind));
        badKind[0] = -1;
        assertNull(LockClaim.decode(badKind));
        badKind[0] = 3; // one past the last code
        assertNull(LockClaim.decode(badKind));
    }
}
