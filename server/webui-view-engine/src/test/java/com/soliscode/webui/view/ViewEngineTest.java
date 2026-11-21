/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ViewEngineTest {

    @Test
    void materializeCreatesAnEmptyTable() {
        final MaterializedTable table = new ViewEngine().materialize("instruments");
        assertEquals("instruments", table.tableId());
        assertEquals(0, table.size());
    }
}
