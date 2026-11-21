/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What the shared charts vectors cannot say: the NUMBER of errors (#272 review). A chart bound to a
 * column whose own declared type is unknown gets that column's error once, not a second "must be one of"
 * for the binding; the vectors only check that an expected message is present.
 */
class ChartColumnsTest {

    @Test
    void aColumnWithAnUnknownDeclaredTypeIsReportedOnceNotAgainForTheBinding() {
        final List<MetadataError> errors = new MetadataValidator().validate("""
                { "metadataVersion": "1.21", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s1", "key": ["k"],
                    "columns": [ { "id": "k", "type": "string" }, { "id": "x", "type": "timestamp" },
                                 { "id": "y", "type": "Float" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "chart", "table": "t",
                    "config": { "chartType": "line", "xAxis": { "column": "x", "type": "time" },
                                "series": [ { "id": "s", "column": "y" } ] } } } ] }
                """);
        assertEquals(1, errors.size(), () -> String.valueOf(errors));
        assertEquals("/tables/0/columns/2/type", errors.get(0).path());
    }
}
