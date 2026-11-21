/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.soliscode.webui.adapter.AdapterProperties.Source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Binding contract for the source {@code singleton} flag (issue #44 slice 4): it is off by default (a
 * source runs on every member) and binds {@code true} when set, so an operator can declare a
 * singleton-by-nature source that the host elects a single active instance for.
 */
class AdapterPropertiesBindingTest {

    /** Bind a source from an explicit property map, for cases the singleton helper cannot express. */
    private static Source bindFrom(final Map<String, String> properties) {
        final MapConfigurationPropertySource source = new MapConfigurationPropertySource();
        properties.forEach(source::put);
        return new Binder(source).bind("webui", AdapterProperties.class).get().adapter().sources().get(0);
    }

    private static Source bindSource(final String singletonProperty) {
        final MapConfigurationPropertySource source = new MapConfigurationPropertySource();
        source.put("webui.adapter.sources[0].id", "src.orders");
        source.put("webui.adapter.sources[0].plugin-id", "soliscode.market-simulator");
        source.put("webui.adapter.sources[0].tables[0].id", "orders");
        source.put("webui.adapter.sources[0].tables[0].key-columns[0]", "orderId");
        if (singletonProperty != null) {
            source.put("webui.adapter.sources[0].singleton", singletonProperty);
        }
        final AdapterProperties bound = new Binder(source).bind("webui", AdapterProperties.class).get();
        return bound.adapter().sources().get(0);
    }

    @Test
    void singletonDefaultsToFalseWhenUnset() {
        final Source source = bindSource(null);
        assertThat(source.singleton()).isFalse();
        assertThat(source.toDefinition().singleton()).isFalse();
    }

    @Test
    void singletonBindsTrueWhenSet() {
        final Source source = bindSource("true");
        assertThat(source.singleton()).isTrue();
        assertThat(source.toDefinition().singleton()).isTrue();
    }

    /**
     * A table's {@code source-options} bind, which is what lets an adapter-hosted Kafka or SQL table name
     * its topic or query at all (#217) — both plugins refuse a table without theirs.
     *
     * <p>Also the reason there is no 2-arg convenience constructor on {@code Table}: adding one made the
     * record ambiguous for the value-object binder and every property came back "left unbound", which
     * compiles clean and only fails when a context starts. This test is what noticed.
     */
    @Test
    void tableSourceOptionsBind() {
        final Source source = bindFrom(Map.of(
                "webui.adapter.sources[0].id", "md",
                "webui.adapter.sources[0].plugin-id", "soliscode.kafka-consumer",
                "webui.adapter.sources[0].tables[0].id", "book",
                "webui.adapter.sources[0].tables[0].key-columns[0]", "sym",
                "webui.adapter.sources[0].tables[0].source-options.topic", "market.book"));

        assertEquals(Map.of("topic", "market.book"), source.tables().get(0).sourceOptions());
        assertEquals("market.book",
                source.toDefinition().tables().get(0).sourceOptions().get("topic"),
                "and it reaches the TableSpec the plugin host receives");
    }

    /** Absent binds to an EMPTY map, not null — TableSpec would NPE on null. */
    @Test
    void absentSourceOptionsBindToAnEmptyMap() {
        final Source source = bindFrom(Map.of(
                "webui.adapter.sources[0].id", "md",
                "webui.adapter.sources[0].plugin-id", "p",
                "webui.adapter.sources[0].tables[0].id", "book",
                "webui.adapter.sources[0].tables[0].key-columns[0]", "sym"));

        assertEquals(Map.of(), source.tables().get(0).sourceOptions());
    }
}
