/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The bounded layout walk of {@link UnlinkRules} (ADR-0050, #314): hostile input costs at most the budget. */
final class UnlinkRulesTest {

    @Test
    void aWideLayoutStopsAtTheNodeBudgetInsteadOfVisitingEveryChild() {
        // A flat split of 10,000 children. Once the budget is spent the walk must stop at once, as
        // MetadataValidator.validateLayout does — not keep looping over the rest, building a JSON
        // pointer for each. Mutation: drop the early `return false` in the child loop → the counter
        // reaches 10,001, one visit per child.
        final ObjectMapper mapper = new ObjectMapper();
        final ObjectNode split = mapper.createObjectNode();
        final ArrayNode children = split.putArray("children");
        for (int i = 0; i < 10_000; i++) {
            children.addObject().putObject("view").put("type", "chart");
        }
        final int[] nodes = {0};
        final List<String> errors = new ArrayList<>();

        final boolean finished = UnlinkRules.layout(split, "/panels/0/layout", new int[] {0},
                (path, message) -> errors.add(path), 0, nodes);

        assertFalse(finished);
        assertEquals(257, nodes[0]); // the split, 255 children, and the one that spent the budget
    }

    @Test
    void nonObjectChildrenCountTowardTheBudgetToo() {
        // The budget is spent before the shape is checked, as validateLayout counts every node. Mutation:
        // check `isObject()` first → 10,000 numeric children are each walked uncounted, and the walk
        // finishes with the counter at 1.
        final ObjectMapper mapper = new ObjectMapper();
        final ObjectNode split = mapper.createObjectNode();
        final ArrayNode children = split.putArray("children");
        for (int i = 0; i < 10_000; i++) {
            children.add(i);
        }
        final int[] nodes = {0};

        final boolean finished = UnlinkRules.layout(split, "/panels/0/layout", new int[] {0},
                (path, message) -> { }, 0, nodes);

        assertFalse(finished);
        assertEquals(257, nodes[0]);
    }
}
