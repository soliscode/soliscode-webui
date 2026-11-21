/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The bounded layout walk of {@link FirstRun} (#315): hostile input costs at most the node budget. */
final class FirstRunTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void aWideLayoutStopsAtTheNodeBudgetInsteadOfVisitingEveryChild() {
        // A flat split of 10,000 view leaves. Mutation: drop the early `return false` in the child loop →
        // the counter reaches 10,001, one visit per child.
        final ObjectNode split = mapper.createObjectNode();
        final ArrayNode children = split.putArray("children");
        for (int i = 0; i < 10_000; i++) {
            children.addObject().putObject("view").put("type", "chart");
        }
        final int[] nodes = {0};
        final List<JsonNode> views = new ArrayList<>();

        final boolean finished = FirstRun.layout(split, views::add, 0, nodes);

        assertFalse(finished);
        assertEquals(257, nodes[0]); // the split, 255 leaves, and the one that spent the budget
        assertEquals(255, views.size());
    }

    @Test
    void nonObjectChildrenCountTowardTheBudgetToo() {
        // Every node is counted before its shape is checked, as validateLayout does. Mutation: check
        // `isObject()` first → 10,000 numeric children are walked uncounted and the counter ends at 1.
        final ObjectNode split = mapper.createObjectNode();
        final ArrayNode children = split.putArray("children");
        for (int i = 0; i < 10_000; i++) {
            children.add(i);
        }
        final int[] nodes = {0};

        final boolean finished = FirstRun.layout(split, view -> { }, 0, nodes);

        assertFalse(finished);
        assertEquals(257, nodes[0]);
    }

    @Test
    void overDeepChildrenCountTowardTheBudgetToo() {
        // A 64-deep chain ending in a split of 10,000 children: each child is past MAX_DEPTH. Mutation: check
        // the depth before counting → the over-deep children are entered uncounted and the walk finishes
        // with the counter at 65.
        final ObjectNode root = mapper.createObjectNode();
        ObjectNode node = root;
        for (int d = 0; d < 64; d++) {
            node = node.putArray("children").addObject();
        }
        final ArrayNode wide = node.putArray("children");
        for (int i = 0; i < 10_000; i++) {
            wide.addObject().putObject("view").put("type", "chart");
        }
        final int[] nodes = {0};

        final boolean finished = FirstRun.layout(root, view -> { }, 0, nodes);

        assertFalse(finished);
        assertEquals(257, nodes[0]);
    }

    @Test
    void manyFirstRunPanelsTimesAWideConsumeSetStaysCheap() {
        // One sink consuming 20,000 types and 20,000 listed sources that emit nothing. Uncapped, every pair
        // scans the whole consume set (seconds, and quadratic in n); past the 16-panel cap the document is refused
        // anyway, so the usefulness check is skipped. Mutation: drop the `opened.size() <= MAX_PANELS`
        // guard → the timeout fails (or, on a fast machine, the 'emits nothing' check).
        final int n = 20_000;
        final ObjectNode root = mapper.createObjectNode();
        final ArrayNode panels = root.putArray("panels");
        final ObjectNode sink = panels.addObject().put("id", "sink");
        final ArrayNode consumes = sink.putObject("view").put("type", "chart").putObject("linking")
                .putArray("consumes");
        final ObjectNode workspace = root.putObject("defaultWorkspace");
        final ArrayNode opened = workspace.putArray("panels").add("sink");
        final ArrayNode sources = workspace.putObject("links").putArray("sink");
        for (int i = 0; i < n; i++) {
            consumes.addObject().put("type", "t" + i).putObject("fields").put("a", "a");
            panels.addObject().put("id", "p" + i).putObject("view").put("type", "chart");
            opened.add("p" + i);
            sources.add("p" + i);
        }
        final List<String> errors = new ArrayList<>();

        assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> FirstRun.check(root, "1.24", (path, message) -> errors.add(message)));
        assertTrue(errors.stream().anyMatch(m -> m.contains("at most " + FirstRun.MAX_PANELS)), errors::toString);
        // The deterministic half: a machine fast enough to beat the timeout still fails here without the guard.
        assertTrue(errors.stream().noneMatch(m -> m.contains("emits nothing")),
                () -> errors.size() + " errors: the usefulness check ran past the cap");
    }
}
