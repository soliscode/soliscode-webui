/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/**
 * Runs the reusable plugin TCK against the system-info plugin (plugin-spi.md §TCK) — with the REAL
 * OSHI sampler, so this doubles as the native-path conformance run (the host process table is never
 * empty, so the SUBSCRIBE suite always has rows to stream).
 */
class SystemInfoPluginTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new SystemInfoPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of("sampleIntervalMs", "100");
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of(SystemInfoPlugin.PROCESSES_TABLE, List.of(SystemInfoPlugin.COL_PID));
    }
}
