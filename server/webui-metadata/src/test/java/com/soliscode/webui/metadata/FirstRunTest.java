package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
}
