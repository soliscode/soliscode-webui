/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.protocol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The Java half of the scope-qualified action id pair (ADR-0029 §7, #148 slice 6), reading the SAME
 * vectors as {@code client/packages/protocol/src/action-id.test.ts}.
 *
 * <p>A wire syntax with two independent implementations is a syntax that will one day disagree — and
 * the disagreement is silent, because each side passes its own tests. These vectors are the only
 * thing that can catch it, so they pin both directions: an accepted id must parse to the given scope
 * and format back to itself, and a rejected one must parse to nothing.
 */
class ActionIdVectorTest {

    private static final Path VECTOR_FILE = Path.of("..", "..", "protocol", "swp", "vectors",
            "action-id", "ids.json");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TestFactory
    List<DynamicTest> actionIdVectors() throws IOException {
        final JsonNode doc = MAPPER.readTree(Files.readString(VECTOR_FILE));
        final List<DynamicTest> tests = new ArrayList<>();
        for (final JsonNode c : doc.path("cases")) {
            tests.add(DynamicTest.dynamicTest(c.path("name").asText(), () -> assertCase(c)));
        }
        for (final JsonNode c : doc.path("unformattable")) {
            tests.add(DynamicTest.dynamicTest("refuses to format: " + c.path("name").asText(),
                    () -> assertUnformattable(c)));
        }
        return tests;
    }

    /**
     * A client names the action, so its length is the client's choice (up to the frame limit). Java runs a
     * repeated group by recursion unless it is possessive: one of these ids used to overflow the stack (#402).
     */
    @Test
    void readsALongDottedIdWithoutOverflowingTheStack() {
        final String ident = "a" + ".a".repeat(200_000);

        final ActionId.Parsed view = ActionId.parse("view:" + ident + "/" + ident + "#" + ident);
        assertNotNull(view);
        assertEquals(ident, view.panelId());
        assertEquals(ident, view.viewId());
        assertEquals(ident, view.name());
        assertNotNull(ActionId.parse("panel:" + ident + "#" + ident));
        assertNotNull(ActionId.parse("global:#" + ident));
        assertNull(ActionId.parse("global:#" + ident + "."));
        assertEquals("global:#" + ident, ActionId.format(ActionId.Kind.GLOBAL, "", "", ident));
        assertNull(ActionId.format(ActionId.Kind.GLOBAL, "", "", ident + "!"));
    }

    private static void assertCase(final JsonNode c) {
        final String id = c.path("id").asText();
        final ActionId.Parsed parsed = ActionId.parse(id);
        final JsonNode expected = c.path("parsed");
        if (expected.isNull() || expected.isMissingNode()) {
            assertNull(parsed, "expected no parse for: " + id);
            return;
        }
        assertNotNull(parsed, "expected a parse for: " + id);
        assertEquals(expected.path("kind").asText(), parsed.kind().name().toLowerCase(Locale.ROOT));
        assertEquals(expected.path("panelId").asText(), parsed.panelId());
        assertEquals(expected.path("viewId").asText(), parsed.viewId());
        assertEquals(expected.path("name").asText(), parsed.name());
        // ROUND TRIP: an id that parses must format back to itself. One direction alone lets the pair
        // drift while both halves keep passing their own suites.
        assertEquals(id, ActionId.format(parsed.kind(), parsed.panelId(), parsed.viewId(),
                parsed.name()), "round trip");
    }

    private static void assertUnformattable(final JsonNode c) {
        final ActionId.Kind kind = ActionId.Kind.valueOf(c.path("kind").asText().toUpperCase(Locale.ROOT));
        assertNull(ActionId.format(kind, c.path("panelId").asText(), c.path("viewId").asText(),
                c.path("actionName").asText()));
    }
}
