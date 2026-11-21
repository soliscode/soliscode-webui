/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/**
 * The kit against {@link RekeyedScopePlugin}: a table that DECLARES its params, so the scope is re-keyed
 * from param ids to row columns before rows are compared, and a stream of every delivery kind, so the
 * scope check replays inserts, patches, deletes and clears in order. Re-key a param wrongly (or not at
 * all) and {@code subscribedRowsBelongToTheScopeAskedFor} goes red here, since no row carries an id.
 */
class RekeyedScopePluginTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new RekeyedScopePlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of();
    }

    @Override
    protected TableSpec table() {
        final List<String> keys = List.of("venue", "tick", "id");
        return new TableSpec("venues", keys, TableSpec.of("venues", keys).schema(), Map.of(), List.of(
                new TableSpec.Param(RekeyedScopePlugin.PARAM_VENUE_ID, "venue", TableSpec.Provenance.CLIENT),
                TableSpec.Param.of(RekeyedScopePlugin.PARAM_TICK)));
    }

    @Override
    protected FieldMap scopeParams() {
        return FieldMap.builder()
                .string(RekeyedScopePlugin.PARAM_VENUE_ID, "XLON")
                .decimal(RekeyedScopePlugin.PARAM_TICK, new BigDecimal("0.50"))
                .string(RekeyedScopePlugin.PARAM_REGION, "EU")
                .build();
    }
}
