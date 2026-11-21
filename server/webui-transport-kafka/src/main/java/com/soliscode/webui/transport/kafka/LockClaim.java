/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.nio.charset.StandardCharsets;

import org.jspecify.annotations.Nullable;

/**
 * One record on the {@code swp.lock} adapter-group lease log (issue #44; plugin-host.md §adapterGroup).
 * The value of a claim record; the record's Kafka key is the {@code sourceId} and its
 * {@code LogAppendTime} timestamp is the logical clock the {@link LockMaterializer} elects on.
 *
 * <ul>
 *   <li>{@link Kind#ACQUIRE} — a bid for a free/expired lease. Its {@code acqOffset} is ignored; the
 *       tenure's acquisition offset IS this record's own offset (assigned by the materializer).</li>
 *   <li>{@link Kind#RENEW} — the holder refreshing its tenure; carries the tenure's {@code acqOffset} so a
 *       materializer that bootstraps mid-tenure (the acquisition record aged out of the retention window)
 *       recovers the original epoch.</li>
 *   <li>{@link Kind#RELEASE} — the holder stepping down; carries {@code acqOffset} so only the current
 *       holder's release frees the lease.</li>
 * </ul>
 *
 * <p>Wire form (Java-only internal bus): {@code [kind:1][acqOffset:8 big-endian][memberId:utf8…]}.
 */
record LockClaim(String memberId, Kind kind, long acqOffset) {

    /** A claim's kind, with the byte it is written as. The codes are wire format: never renumber one. */
    enum Kind {
        ACQUIRE(0),
        RENEW(1),
        RELEASE(2);

        private final byte code;

        Kind(final int wireCode) {
            this.code = (byte) wireCode;
        }

        byte code() {
            return code;
        }

        /** The kind written as {@code code}, or {@code null} for an unknown one. */
        static @Nullable Kind ofCode(final int code) {
            return switch (code) {
                case 0 -> ACQUIRE;
                case 1 -> RENEW;
                case 2 -> RELEASE;
                default -> null;
            };
        }
    }

    private static final int HEADER_LEN = 1 + Long.BYTES;

    byte[] encode() {
        final byte[] member = memberId.getBytes(StandardCharsets.UTF_8);
        final byte[] out = new byte[HEADER_LEN + member.length];
        out[0] = kind.code();
        long v = acqOffset;
        for (int i = Long.BYTES; i >= 1; i--) {
            out[i] = (byte) (v & 0xFF);
            v >>>= Byte.SIZE;
        }
        System.arraycopy(member, 0, out, HEADER_LEN, member.length);
        return out;
    }

    /** Decodes a claim, or {@code null} if the bytes are malformed (an unknown kind or a short record). */
    static @Nullable LockClaim decode(final byte @Nullable [] value) {
        if (value == null || value.length < HEADER_LEN) {
            return null;
        }
        final Kind kind = Kind.ofCode(value[0]);
        if (kind == null) {
            return null;
        }
        long acqOffset = 0;
        for (int i = 1; i <= Long.BYTES; i++) {
            acqOffset = (acqOffset << Byte.SIZE) | (value[i] & 0xFF);
        }
        final String member = new String(value, HEADER_LEN, value.length - HEADER_LEN, StandardCharsets.UTF_8);
        return new LockClaim(member, kind, acqOffset);
    }
}
