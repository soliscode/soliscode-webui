/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/** Runs the reusable TCK against {@link FakeFullPlugin}, exercising the snapshot, QUERY, and COMMAND suites. */
class FakeFullPluginTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new FakeFullPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of("count", "6");
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("t", List.of("symbol"), TableSchema.of(
                TableSchema.column("symbol", FieldType.STRING), TableSchema.column("v", FieldType.INT64)));
    }

    @Override
    protected boolean providesSnapshot() {
        return true;
    }

    @Override
    protected QuerySpec querySpec() {
        return new QuerySpec("q", FieldMap.empty(), 3);
    }

    @Override
    protected CommandRequest commandRequest() {
        return new CommandRequest("c", UUID.randomUUID(), FieldMap.empty(), Map.of(), Duration.ofSeconds(2));
    }
}
