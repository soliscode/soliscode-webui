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
import com.fasterxml.jackson.databind.node.MissingNode;
import com.soliscode.webui.metadata.ActionControls.Scope;
import com.soliscode.webui.metadata.ActionControls.Site;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link ActionControls} rules the shared {@code actions-framework} vectors leave untaken: null and
 * blank spellings that must read as absent, the dropdown and confirm refusals, and the pre-1.9
 * {@code defaultsFromServer} name rule. Each asserts the exact errors, path and message.
 */
final class ActionControlsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Site GLOBAL_18 = new Site(Scope.GLOBAL, null, null, false, false);
    private static final Site ROW_19 = new Site(Scope.ROW, "p", "v", true, false);

    /** A command {@code c} with one enum param {@code side}, the shape a dropdown collects. */
    private static final String SIDE_COMMAND =
            "[{\"id\":\"c\",\"params\":[{\"id\":\"side\",\"type\":\"enum\",\"values\":[\"buy\",\"sell\"]}]}]";

    private final List<String> errors = new ArrayList<>();

    private static JsonNode json(final String text) {
        try {
            return MAPPER.readTree(text);
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException(text, e);
        }
    }

    private boolean check(final String action, final Site site, final String commands, final String tables) {
        return ActionControls.check(json(action), "/a", site, (path, message) -> errors.add(path + ": " + message),
                MissingNode.getInstance(), json(commands), json(tables));
    }

    private boolean check(final String action, final Site site, final String commands) {
        return check(action, site, commands, "[]");
    }

    @Test
    void aNonStringControlIsUnknownAndStopsTheControlRules() {
        final boolean targetRequired = check("{\"name\":\"a\",\"control\":7,\"state\":{}}", GLOBAL_18, "[]");

        assertTrue(targetRequired);
        assertEquals(List.of("/a/control: unknown action control (expected one of [button, dropdown, toggle])"),
                errors);
    }

    /** An action's name has no length limit, so the identifier rule must not recurse per segment (#402). */
    @Test
    void aLongDottedNameIsCheckedWithoutOverflowingTheStack() {
        final Site global19 = new Site(Scope.GLOBAL, null, null, true, false);
        final String name = "a" + ".a".repeat(200_000);

        check("{\"name\":\"" + name + "\",\"target\":{\"command\":\"c\"}}", global19, "[{\"id\":\"c\"}]");
        assertEquals(List.of(), errors);

        check("{\"name\":\"" + name + "!\",\"target\":{\"command\":\"c\"}}", global19, "[{\"id\":\"c\"}]");
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).startsWith("/a/name: an action name must be a namespaced identifier"));
    }

    @Test
    void nullControlParamAndIconsReadAsAbsentOnAButton() {
        // A null `control` is a button, and a null `target.param` or `icons` is not a declaration, so none
        // of the dropdown- or toggle-only refusals fires. Mutation: test only `isMissingNode()` on any of
        // the three → an error appears.
        final boolean targetRequired = check(
                "{\"name\":\"a\",\"control\":null,\"icons\":null,\"target\":{\"command\":\"c\",\"param\":null}}",
                GLOBAL_18, "[{\"id\":\"c\"}]");

        assertTrue(targetRequired);
        assertEquals(List.of(), errors);
    }

    @Test
    void blankAndNullStateSourcesCountAsNone() {
        // A blank `setting`/`table` and a null `when` are not sources, so the toggle declares zero.
        check("{\"name\":\"a\",\"control\":\"toggle\",\"icons\":{\"on\":\"x\",\"off\":\"y\"},"
                + "\"state\":{\"setting\":\" \",\"when\":null,\"table\":\" \"}}", GLOBAL_18, "[]");

        assertEquals(List.of("/a/state: a toggle requires EXACTLY ONE of 'setting', 'when' or 'table'"), errors);
    }

    @Test
    void aDropdownWithAnEmptyParamCollectsNothing() {
        check("{\"name\":\"a\",\"control\":\"dropdown\",\"target\":{\"command\":\"c\",\"param\":\"\"}}",
                GLOBAL_18, SIDE_COMMAND);

        assertEquals(List.of("/a/target/param: a dropdown requires a 'param' to collect"), errors);
    }

    @Test
    void aDropdownOverAnUnknownCommandLeavesTheReferenceToTheTargetValidator() {
        // A null `bulk` is no bulk, and an unknown command is reported by the target validator, not here.
        check("{\"name\":\"a\",\"control\":\"dropdown\",\"target\":{\"command\":\"nope\",\"param\":\"side\","
                + "\"bulk\":null}}", GLOBAL_18, SIDE_COMMAND);

        assertEquals(List.of(), errors);
    }

    @Test
    void aCommandParamWithoutAnIdIsNotCountedAsUnbound() {
        // Mutation: count the id-less param → "command c leaves 2".
        check("{\"name\":\"a\",\"control\":\"dropdown\",\"target\":{\"command\":\"c\",\"param\":\"side\"}}",
                GLOBAL_18, "[{\"id\":\"c\",\"params\":[{\"type\":\"string\"},"
                        + "{\"id\":\"side\",\"type\":\"enum\",\"values\":[\"buy\"]}]}]");

        assertEquals(List.of(), errors);
    }

    @Test
    void aNullModeIsAnAbsentModeAndANullConfirmIsNoConfirm() {
        check("{\"name\":\"a\",\"target\":{\"command\":\"c\",\"mode\":null,\"confirm\":null}}", GLOBAL_18,
                "[{\"id\":\"c\"}]");

        assertEquals(List.of(), errors);
    }

    @Test
    void aToggleMayNotDeclareFormModeOrConfirm() {
        check("{\"name\":\"a\",\"control\":\"toggle\",\"icons\":{\"on\":\"x\",\"off\":\"y\"},"
                + "\"state\":{\"when\":\"row.on\"},\"target\":{\"command\":\"c\",\"mode\":\"form\","
                + "\"confirm\":\"Sure?\"}}", ROW_19, "[{\"id\":\"c\"}]");

        assertEquals(List.of(
                "/a/target/mode: a toggle collects no parameters through a form; it is implicitly 'submit'",
                "/a/target/confirm: 'confirm' requires an explicit mode 'submit' (under 'form' it would gate "
                        + "opening the form, not submitting the command)",
                "/a/target/confirm: a toggle cannot declare 'confirm': its pending state is claimed at click, "
                        + "and a confirmation would open a window in which the data can change"),
                errors);
    }

    @Test
    void aConfirmMustBeANonBlankString() {
        check("{\"name\":\"a\",\"target\":{\"command\":\"c\",\"mode\":\"submit\",\"confirm\":5}}", GLOBAL_18,
                "[{\"id\":\"c\"}]");
        check("{\"name\":\"a\",\"target\":{\"command\":\"c\",\"mode\":\"submit\",\"confirm\":\"  \"}}", GLOBAL_18,
                "[{\"id\":\"c\"}]");

        assertEquals(List.of("/a/target/confirm: 'confirm' must be a non-blank string",
                "/a/target/confirm: 'confirm' must be a non-blank string"), errors);
    }

    @Test
    void aPre19DefaultsFromServerTargetNeedsAnIdentifierName() {
        // The matching command is the second entry, so the lookup skips one first.
        final String commands = "[{\"id\":\"other\"},{\"id\":\"c\",\"defaultsFromServer\":true}]";
        check("{\"name\":\"ok.name\",\"target\":{\"command\":\"c\"}}", GLOBAL_18, commands);
        assertEquals(List.of(), errors);

        check("{\"name\":\"bad:name\",\"target\":{\"command\":\"c\"}}", GLOBAL_18, commands);
        assertEquals(List.of("/a/name: an action targeting a 'defaultsFromServer' command requires a namespaced "
                + "identifier name (it must be addressable on the wire): bad:name"), errors);
    }

    @Test
    void thePre19DefaultsRuleSkipsAnUnknownCommandAndANonArrayCommandsBlock() {
        check("{\"name\":\"bad:name\",\"target\":{\"command\":\"c\"}}", GLOBAL_18, "[{\"id\":\"other\"}]");
        check("{\"name\":\"bad:name\",\"target\":{\"command\":\"c\"}}", GLOBAL_18,
                "{\"c\":{\"id\":\"c\",\"defaultsFromServer\":true}}");

        assertEquals(List.of(), errors);
    }

    @Test
    void aToggleBoundToAVirtualTableSkipsTheColumnChecks() {
        // A virtual table has no static schema; an undeclared column there is not an error.
        final boolean targetRequired = check("{\"name\":\"a\",\"control\":\"toggle\","
                        + "\"icons\":{\"on\":\"x\",\"off\":\"y\"},"
                        + "\"state\":{\"table\":\"t\",\"key\":\"row.k\",\"column\":\"undeclared\"},"
                        + "\"target\":{\"command\":\"c\"}}",
                ROW_19, "[{\"id\":\"c\"}]", "[{\"id\":\"t\",\"type\":\"virtual\",\"key\":[\"k\"]}]");

        assertTrue(targetRequired);
        assertEquals(List.of(), errors);
    }

    @Test
    void anUnknownPlacementIsRejectedFrom19() {
        check("{\"name\":\"a\",\"placement\":\"sidebar\"}", new Site(Scope.GLOBAL, null, null, true, false), "[]");

        assertEquals(List.of("/a/placement: unknown placement 'sidebar' (expected one of [context, menu, "
                + "row-inline])"), errors);
    }

    @Test
    void aWellFormedSettingsToggleNeedsNoTarget() {
        final boolean targetRequired = ActionControls.check(json("{\"name\":\"a\",\"control\":\"toggle\","
                        + "\"icons\":{\"on\":\"x\",\"off\":\"y\"},\"state\":{\"setting\":\"grid.dense\"}}"),
                "/a", GLOBAL_18, (path, message) -> errors.add(path + ": " + message),
                json("[{\"id\":\"grid.dense\",\"type\":\"boolean\",\"scopes\":[\"app\"]}]"), json("[]"),
                json("[]"));

        assertFalse(targetRequired);
        assertEquals(List.of(), errors);
    }
}
