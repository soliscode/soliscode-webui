/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.adapter.AdapterProperties.Adapter;
import com.soliscode.webui.adapter.AdapterProperties.InboundThrottle;
import com.soliscode.webui.adapter.AdapterProperties.Kafka;
import com.soliscode.webui.adapter.AdapterProperties.Plugins;
import com.soliscode.webui.adapter.AdapterProperties.Source;
import com.soliscode.webui.adapter.AdapterProperties.Table;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit coverage for the {@link AdapterHost} plugin-loading branch — no broker, no Spring context. With
 * {@code dev-simulator} off and a {@code plugins.dir} that contains no matching plugin, a configured
 * source must fail closed (the host goes down the discovery path and rejects the unknown plugin) rather
 * than silently falling back to the compiled-in simulator.
 */
class AdapterHostTest {

    @Test
    void failsClosedWhenConfiguredPluginIsNotInTheDirectory(@TempDir final Path emptyPluginsDir) {
        final AdapterProperties props = new AdapterProperties("kafka",
                new Kafka("localhost:9092", ""),
                new Plugins(emptyPluginsDir.toString()),
                new Adapter("default", true, false, List.of(new Source("prices-sim",
                        "soliscode.market-simulator", Map.of(),
                        List.of(new Table("prices", List.of("symbol"), Map.of())),
                        new InboundThrottle(0, 0, true), false))));
        final AdapterHost host = new AdapterHost(props);
        try {
            assertThatThrownBy(host::start)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("no plugin");
        } finally {
            host.stop();
        }
    }
}
