/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A source table's declared feed, {@code mode}/{@code refreshMs} (1.16): each refusal with its path and
 * message, and the feed each declaration resolves to — the pushed default whenever one is refused.
 */
final class TableFeedTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final List<String> errors = new ArrayList<>();

    private TableFeed.Declared check(final String table, final String version) {
        try {
            return TableFeed.check(MAPPER.readTree(table), "/tables/0", version,
                    (path, message) -> errors.add(path + ": " + message));
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Test
    void aNullModeAndRefreshAreTheSubscribeDefault() {
        final TableFeed.Declared declared = check("{ \"mode\": null, \"refreshMs\": null }", "1.16");

        assertEquals(new TableFeed.Declared("subscribe", 0), declared);
        assertFalse(declared.isPull());
        assertEquals(List.of(), errors);
    }

    @Test
    void aFeedBefore116IsRefusedAndPushes() {
        assertEquals(new TableFeed.Declared("subscribe", 0), check("{ \"mode\": \"snapshot\" }", "1.15"));
        assertEquals(List.of("/tables/0: 'mode'/'refreshMs' require metadataVersion 1.16 or later (document "
                + "declares 1.15)"), errors);
    }

    @Test
    void anUnknownModeIsRefusedAndPushes() {
        assertEquals(new TableFeed.Declared("subscribe", 0), check("{ \"mode\": \"poll\" }", "1.16"));
        assertEquals(List.of("/tables/0/mode: a table's 'mode' is one of [snapshot, subscribe]: poll"), errors);
    }

    @Test
    void aRefreshMustBeANonNegativeWholeNumber() {
        assertEquals(new TableFeed.Declared("snapshot", 0),
                check("{ \"mode\": \"snapshot\", \"refreshMs\": -1 }", "1.16"));
        check("{ \"mode\": \"snapshot\", \"refreshMs\": \"500\" }", "1.16");

        assertEquals(List.of(
                "/tables/0/refreshMs: 'refreshMs' is a non-negative whole number of milliseconds: -1",
                "/tables/0/refreshMs: 'refreshMs' is a non-negative whole number of milliseconds: \"500\""), errors);
    }

    @Test
    void onlyASnapshotTableHasACadenceAndItIsAtLeast100Ms() {
        check("{ \"refreshMs\": 1000 }", "1.16");
        check("{ \"mode\": \"snapshot\", \"refreshMs\": 50 }", "1.16");

        assertEquals(List.of("/tables/0/refreshMs: only a 'snapshot' table has a refresh cadence; a subscribe "
                        + "table is fed by its source as rows change",
                "/tables/0/refreshMs: 'refreshMs' is at least 100ms: a whole scope is re-materialised on every tick"),
                errors);
    }

    @Test
    void aSnapshotWithNoCadenceOrAValidOneIsPulled() {
        final TableFeed.Declared manual = check("{ \"mode\": \"snapshot\", \"refreshMs\": 0 }", "1.16");
        final TableFeed.Declared ticking = check("{ \"mode\": \"snapshot\", \"refreshMs\": 100 }", "1.16");

        assertTrue(manual.isPull());
        assertEquals(new TableFeed.Declared("snapshot", 100), ticking);
        assertEquals(List.of(), errors);
    }
}
