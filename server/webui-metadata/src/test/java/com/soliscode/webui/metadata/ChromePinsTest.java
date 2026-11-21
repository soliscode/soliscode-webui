/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which app settings a topbar pin may name (ADR-0023): only one the client keeps (a NUL-free id, a known
 * type, at least one valid scope) and whose scopes include {@code global}.
 */
final class ChromePinsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void aPinNamesOnlyAKeptGlobalSetting() throws JsonProcessingException {
        final String settings = """
                [ { "id": "nul\\u0000id", "type": "boolean", "scopes": ["global"] },
                  { "id": "flat", "type": "boolean", "scopes": "global" },
                  { "id": "app.only", "type": "boolean", "scopes": ["app"] },
                  { "id": "global.only", "type": "boolean", "scopes": ["global"] } ]
                """;
        final List<String> errors = new ArrayList<>();
        ChromePins.checkTopbarPins(MAPPER.readTree("{ \"topbar\": { \"pins\": [\"nul\\u0000id\", \"flat\","
                        + " \"app.only\", \"global.only\"] } }"), MAPPER.readTree(settings), true,
                Set.of("boolean"), Set.of("global", "app", "panel"), Set.of(), false,
                (path, message) -> errors.add(path + ": " + message));

        assertEquals(List.of(
                "/chrome/topbar/pins/0: pin 'nul\u0000id' is not an app setting with global scope or a "
                        + "framework-pinnable id []",
                "/chrome/topbar/pins/1: pin 'flat' is not an app setting with global scope or a framework-pinnable"
                        + " id []",
                "/chrome/topbar/pins/2: pin 'app.only' is not an app setting with global scope or a "
                        + "framework-pinnable id []"), errors);
    }
}
