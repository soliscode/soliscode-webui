/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@link CompiledCommand}'s checks: each blank id, and a deadline that is not positive, is refused. */
class CompiledCommandTest {

    private static CompiledCommand command(final String id, final String source, final String group,
            final long timeoutMs) {
        return new CompiledCommand(id, source, group, timeoutMs, Set.of(), List.of(), Set.of(), List.of());
    }

    @Test
    void eachBlankIdIsRefused() {
        for (final String[] ids : new String[][] {{" ", "s", "g"}, {"c", "", "g"}, {"c", "s", "\t"}}) {
            final IllegalArgumentException refused =
                    assertThrows(IllegalArgumentException.class, () -> command(ids[0], ids[1], ids[2], 1));
            assertEquals("commandId, sourceId and adapterGroup must not be blank", refused.getMessage());
        }
    }

    @Test
    void aDeadlineThatIsNotPositiveIsRefused() {
        for (final long timeout : new long[] {0, -1}) {
            final IllegalArgumentException refused =
                    assertThrows(IllegalArgumentException.class, () -> command("c", "s", "g", timeout));
            assertEquals("timeoutMs must be positive: " + timeout, refused.getMessage());
        }
    }

    @Test
    void anAcceptedCommandHoldsCopiesOfItsCollections() {
        final List<ParamValidator> params = new ArrayList<>();
        final CompiledCommand accepted =
                new CompiledCommand("c", "s", "g", 1, Set.of("r"), params, Set.of(), List.of());
        params.add(ParamValidator.scalar("p", FieldType.STRING, false, Set.of(), null, null));
        assertEquals(List.of(), accepted.params(), "a later change to the caller's list is not seen");
        assertEquals(Set.of("r"), accepted.requiredRoles());
        assertEquals(1, accepted.timeoutMs());
    }
}
