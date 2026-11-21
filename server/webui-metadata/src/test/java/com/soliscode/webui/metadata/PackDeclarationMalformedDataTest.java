/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A view type whose {@code data} is malformed (#330's NullAway pass): it is reported and refused, never
 * built with a null feed, and it claims no name, so it is no one's duplicate. The vectors pin accept/reject
 * parity only; this pins the error list.
 */
class PackDeclarationMalformedDataTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode pack(final String viewTypes) throws Exception {
        return JSON.readTree("{\"id\":\"probe\",\"version\":\"1.0.0\",\"contract\":1,\"viewTypes\":[" + viewTypes
                + "]}");
    }

    private static String viewType(final String data) {
        return "{\"name\":\"x\",\"title\":\"X\"" + data + ",\"slots\":{\"a\":{\"types\":[\"string\"]}}}";
    }

    private static List<String> paths(final PackDeclaration.Parsed parsed) {
        return parsed.errors().stream().map(MetadataError::path).toList();
    }

    @Test
    void aMissingOrNonObjectOrUnknownModeFeedIsRefusedWithItsOwnError() throws Exception {
        for (final String data : List.of("", ",\"data\":\"rows\"", ",\"data\":{\"mode\":\"bogus\"}")) {
            final PackDeclaration.Parsed parsed = PackDeclaration.parse(pack(viewType(data)));
            assertNull(parsed.declaration(), data);
            final String expected = data.contains("bogus") ? "/viewTypes/0/data/mode" : "/viewTypes/0/data";
            assertEquals(List.of(expected), paths(parsed), data);
        }
    }

    @Test
    void aViewTypeWithMalformedDataClaimsNoName() throws Exception {
        // The second is valid and has the first's name; the first never registered, so no duplicate.
        final PackDeclaration.Parsed parsed = PackDeclaration.parse(pack(viewType(",\"data\":1") + ","
                + viewType(",\"data\":{\"mode\":\"rows\"}")));
        assertEquals(List.of("/viewTypes/0/data"), paths(parsed));
    }

    @Test
    void aViewTypeWithMalformedDataAfterAValidOneOfTheSameNameIsNotItsDuplicate() throws Exception {
        final PackDeclaration.Parsed parsed = PackDeclaration.parse(pack(viewType(",\"data\":{\"mode\":\"rows\"}")
                + "," + viewType(",\"data\":1")));
        assertEquals(List.of("/viewTypes/1/data"), paths(parsed));
    }

    @Test
    void aDuplicateOfAValidViewTypeIsStillReported() throws Exception {
        final String valid = viewType(",\"data\":{\"mode\":\"rows\"}");
        final PackDeclaration.Parsed parsed = PackDeclaration.parse(pack(valid + "," + valid));
        assertEquals(List.of("/viewTypes/1/name"), paths(parsed));
    }
}
