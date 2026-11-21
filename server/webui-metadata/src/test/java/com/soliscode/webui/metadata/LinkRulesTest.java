/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The {@link LinkRules} refusals the shared link vectors leave untaken: a null rules array, a rule with no
 * {@code type}, and a {@code fields} map that is empty or not an object. Each pins path and message.
 */
final class LinkRulesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final List<String> errors = new ArrayList<>();

    private void check(final String rules, final boolean isEmit) {
        try {
            LinkRules.check(MAPPER.readTree(rules), "t", "/l", isEmit, MAPPER.readTree("{}"), Set.of(),
                    Map.of("sym", "string"), Set.of("filter"), (path, message) -> errors.add(path + ": " + message));
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Test
    void aNullRulesArrayIsAbsent() {
        check("null", true);

        assertEquals(List.of(), errors);
    }

    @Test
    void aRuleWithNoTypeIsRefusedAndItsFieldsStillChecked() {
        check("[ { \"fields\": { \"ctx.sym\": \"nope\" } } ]", true);

        assertEquals(List.of("/l/0/type: a linking rule requires a 'type'",
                "/l/0/fields: column 'nope' not found on table 't'"), errors);
    }

    @Test
    void anEmptyOrNonObjectFieldsMapIsRefusedOnce() {
        check("[ { \"type\": \"fdc3.instrument\", \"reaction\": \"filter\", \"fields\": {} },"
                + " { \"type\": \"fdc3.instrument\", \"reaction\": \"filter\", \"fields\": [\"sym\"] } ]", false);

        assertEquals(List.of("/l/0/fields: a linking rule requires a non-empty 'fields' map",
                "/l/1/fields: a linking rule requires a non-empty 'fields' map"), errors);
    }

    @Test
    void aConsumeMapsAKnownColumn() {
        check("[ { \"type\": \"fdc3.instrument\", \"reaction\": \"filter\", \"fields\": { \"sym\": \"id.ticker\" } } ]",
                false);

        assertEquals(List.of(), errors);
    }
}
