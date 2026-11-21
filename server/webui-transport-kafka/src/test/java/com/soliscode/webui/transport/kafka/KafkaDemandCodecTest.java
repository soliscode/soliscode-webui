/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The demand value decoder, tested on its own because the way it used to fail was not survivable (#195).
 *
 * <p>{@code Set.of(...)} rejects a duplicate element with {@code IllegalArgumentException}, and the
 * decoder ran inside a consumer loop whose only handler sat outside the {@code while}. One record the
 * decoder merely disliked therefore ended an adapter's whole demand plane for the life of the process —
 * and because the topic is compacted and read from the beginning, the same record did it again on every
 * restart. The encoder cannot produce a duplicate today; that is a property of the current writer, not of
 * a compacted topic any producer version can write to, which is exactly the assumption that made this
 * unsurvivable rather than merely wrong.
 */
final class KafkaDemandCodecTest {

    private static Set<String> decode(final String wire) {
        return KafkaTransport.decodeDemand(wire.getBytes(StandardCharsets.UTF_8));
    }

    /** The ordinary case, so the hardening is not mistaken for a behaviour change. */
    @Test
    void decodesANewlineDelimitedSet() {
        assertEquals(Set.of("table.a", "table.b"), decode("table.a\ntable.b"));
    }

    @Test
    void anEmptyValueIsAnEmptySet() {
        assertEquals(Set.of(), decode(""));
    }

    /** The record that used to be fatal: a duplicate now collapses, because a set is what was asked for. */
    @Test
    void aDuplicateCollapsesRatherThanThrowing() {
        assertEquals(Set.of("table.a", "table.b"), decode("table.a\ntable.b\ntable.a"));
    }

    /**
     * A trailing newline is absorbed, because {@code String.split} drops trailing empty strings. Pinned
     * because the natural guess is the other one — that it yields an empty-string element — and an empty
     * table id reaching the demand set would be a silent inert entry nobody could account for. Note the
     * asymmetry this fixes in place: a LEADING or interior blank line does produce an empty element, and
     * that one is merely inert downstream ({@code SourceRuntime.applyDemanded} skips an unknown id)
     * rather than fatal, which is the trade this decoder is making everywhere.
     */
    @Test
    void aTrailingNewlineIsAbsorbed() {
        assertEquals(Set.of("table.a"), decode("table.a\n"));
    }

    /** ...whereas an interior blank line does yield one, and is inert rather than fatal. */
    @Test
    void anInteriorBlankLineIsInertNotFatal() {
        assertEquals(Set.of("table.a", "", "table.b"), decode("table.a\n\ntable.b"));
    }
}
