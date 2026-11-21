/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/** Proves the TCK passes against a conformant reference plugin (plugin-spi.md §testing). */
class FakeSubscribePluginTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new FakeSubscribePlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of("count", "4", "ratePerSecond", "200");
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("instruments", List.of("symbol"));
    }
}
