/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * `defaultsFromServer` publish rules (ADR-0029 §7/§9, #148 slice 5).
 *
 * <p>It is declared on the COMMAND, not the action: it is the opt-in to ask about <em>this command's</em>
 * parameters, and the servicer is routed by the target command.
 */
class CommandDefaultsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<String> errorsFor(final String commandJson) {
        final List<String> errors = new ArrayList<>();
        try {
            CommandDefaults.check(MAPPER.readTree(commandJson), "/commands/0",
                    (path, message) -> errors.add(path + ": " + message));
        } catch (final Exception e) {
            throw new AssertionError(e);
        }
        return errors;
    }

    @Test
    void absentIsTheOrdinaryCase() {
        assertEquals(List.of(), errorsFor("{\"id\":\"c\"}"));
    }

    @Test
    void trueWithParamsIsAccepted() {
        // The ACCEPT direction. A rule asserted only by its rejections can be inverted and every
        // rejection test still passes.
        assertEquals(List.of(),
                errorsFor("{\"id\":\"c\",\"defaultsFromServer\":true,\"params\":[{\"id\":\"qty\"}]}"));
    }

    @Test
    void falseIsAcceptedWithOrWithoutParams() {
        // Opting OUT explicitly is not a mis-declaration, so it must not be judged against params it
        // has no intention of defaulting.
        assertEquals(List.of(), errorsFor("{\"id\":\"c\",\"defaultsFromServer\":false}"));
    }

    @Test
    void trueOnACommandWithNoParamsIsRejected() {
        // It would publish cleanly, cost a round trip on every form open, and have nowhere to put the
        // answer — the shape this ADR keeps finding: a declaration accepted and then meaningless.
        final List<String> errors = errorsFor("{\"id\":\"c\",\"defaultsFromServer\":true}");
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("nowhere to put the answer"), errors.toString());
    }

    @Test
    void trueOnACommandWithAnEmptyParamsArrayIsRejected() {
        assertEquals(1, errorsFor("{\"id\":\"c\",\"defaultsFromServer\":true,\"params\":[]}").size());
    }

    @Test
    void aNonBooleanIsRejectedRatherThanCoerced() {
        // A string "true" is a typo, not an opt-in. Coercing it would buy a round trip per open that
        // nobody asked for, and the author would never learn.
        final List<String> errors = errorsFor("{\"id\":\"c\",\"defaultsFromServer\":\"true\"}");
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("must be a boolean"), errors.toString());
    }

    @Test
    void nullIsTreatedAsAbsent() {
        assertEquals(List.of(), errorsFor("{\"id\":\"c\",\"defaultsFromServer\":null}"));
    }
}
