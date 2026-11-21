/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The {@code refreshes} skips the command-compile vectors leave untaken (#316): each is a case where
 * another rule owns the error, so {@link CommandRules} must report nothing, and {@link
 * CommandRules#refreshResolver} must resolve only what {@link CommandRules#check} would accept.
 */
final class CommandRulesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final List<String> errors = new ArrayList<>();

    /** A 1.29 document: source {@code s} in group {@code g}, an id-less source, and {@code tables}. */
    private static JsonNode doc(final String tables, final String command) {
        try {
            return MAPPER.readTree("""
                    { "metadataVersion": "1.29",
                      "dataSources": [ { "id": "s", "adapterGroup": "g" }, { "id": "", "adapterGroup": "h" } ],
                      "tables": %s, "commands": [ %s ] }
                    """.formatted(tables, command));
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String command(final String source, final String refreshes) {
        return "{ \"id\": \"c\", \"source\": \"" + source + "\", \"timeoutMs\": 5000, \"refreshes\": "
                + refreshes + " }";
    }

    private void check(final JsonNode root) {
        CommandRules.check(root, (path, message) -> errors.add(path + ": " + message));
    }

    @Test
    void aNullRefreshesIsAbsent() {
        check(doc("[]", command("s", "null")));

        assertEquals(List.of(), errors);
    }

    @Test
    void aTableOfAnUnknownTypeIsLeftToTheValidator() {
        check(doc("[ { \"id\": \"t\", \"type\": \"weird\", \"source\": \"s\", \"mode\": \"snapshot\" } ]",
                command("s", "[\"t\"]")));

        assertEquals(List.of(), errors);
    }

    @Test
    void anUnknownCommandSourceOrTableSourceLeavesNoGroupToCompare() {
        // Both are the validator's own errors ("unknown source"); there is no group to compare here.
        final String tables = "[ { \"id\": \"t\", \"type\": \"source\", \"source\": \"s\", \"mode\": \"snapshot\" },"
                + " { \"id\": \"u\", \"type\": \"source\", \"source\": \"nope\", \"mode\": \"snapshot\" } ]";
        check(doc(tables, command("nope", "[\"t\"]")));
        check(doc(tables, command("s", "[\"u\"]")));

        assertEquals(List.of(), errors);
    }

    @Test
    void theResolverSkipsWhatCheckRefusesAndResolvesEachTableOnce() {
        final JsonNode root = doc("[ { \"id\": \"t\", \"type\": \"source\", \"source\": \"s\","
                        + " \"mode\": \"snapshot\" }, { \"id\": \"\", \"type\": \"source\", \"source\": \"s\" } ]",
                command("s", "[5, \"\", \"x\", \"t\", \"t\"]"));

        assertEquals(List.of(new CommandRules.Refresh("s", "t")),
                CommandRules.refreshResolver(root).apply(root.path("commands").get(0)));
    }
}
