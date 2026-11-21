/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Malformed shapes in a pack declaration that {@code metadata/vectors/packs/} leaves untaken: a non-object
 * root, slot, slot type, option and intent param, and an unknown {@code downsample}. The vectors pin
 * accept/reject parity with panel-sdk's parser; this pins each error's path and message.
 */
final class PackDeclarationShapesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static List<String> errors(final String root) {
        try {
            return PackDeclaration.parse(JSON.readTree(root)).errors().stream()
                    .map(e -> e.path() + ": " + e.message()).toList();
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** A contract-2 pack whose one rows-mode view type carries {@code slots} and {@code extra} keys. */
    private static List<String> viewTypeErrors(final String slots, final String extra) {
        return errors("{\"id\":\"probe\",\"version\":\"1.0.0\",\"contract\":2,\"viewTypes\":[{\"name\":\"x\","
                + "\"title\":\"X\",\"data\":{\"mode\":\"rows\"},\"slots\":" + slots + extra + "}]}");
    }

    @Test
    void aNonObjectRootIsRefused() {
        assertEquals(List.of("/: a pack declaration must be a JSON object"), errors("[]"));
    }

    @Test
    void slotsMustBeANonEmptyObjectOfObjects() {
        assertEquals(List.of("/viewTypes/0/slots: a view type declares at least one slot"), viewTypeErrors("[]", ""));
        assertEquals(List.of("/viewTypes/0/slots/a: a slot must be an object"), viewTypeErrors("{\"a\":5}", ""));
    }

    @Test
    void aSlotsTypesMustBeAKnownColumnTypeList() {
        assertEquals(List.of("/viewTypes/0/slots/a/types: a slot accepts at least one column type"),
                viewTypeErrors("{\"a\":{\"types\":\"string\"}}", ""));
        assertEquals(List.of("/viewTypes/0/slots/a/types: unknown column type: 5"),
                viewTypeErrors("{\"a\":{\"types\":[5]}}", ""));
    }

    @Test
    void anOptionAndAnIntentParamMustBeObjects() {
        assertEquals(List.of("/viewTypes/0/options/0: must be an object",
                "/viewTypes/0/commands/0/params/0: a param must be an object"),
                viewTypeErrors("{\"a\":{\"types\":[\"string\"]}}", ",\"options\":[5],"
                        + "\"commands\":[{\"id\":\"open\",\"title\":\"Open\",\"params\":[5]}]"));
    }

    @Test
    void anUnknownDownsampleIsRefused() {
        assertEquals(List.of("/viewTypes/0/data/downsample: downsample must be 'lttb' or 'none'"),
                errors("{\"id\":\"probe\",\"version\":\"1.0.0\",\"contract\":1,\"viewTypes\":[{\"name\":\"x\","
                        + "\"title\":\"X\",\"data\":{\"mode\":\"series\",\"x\":\"t\",\"downsample\":\"avg\"},"
                        + "\"slots\":{\"t\":{\"types\":[\"timestamp\"]}}}]}"));
    }
}
