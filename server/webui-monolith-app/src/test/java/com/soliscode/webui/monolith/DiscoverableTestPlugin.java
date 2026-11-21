/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Set;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;

/**
 * The plugin inside the jar {@link PluginJarFixture} builds — a plugin id no bundled source claims, so
 * discovery loads it and the merge keeps it.
 *
 * <p>It does nothing beyond existing. What is under test is whether the monolith reaches a jar in
 * {@code webui.plugins.dir} at all, and this class is loaded by the host's child-first loader from that
 * jar rather than from the test classpath.
 */
public final class DiscoverableTestPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = "test.discovered";

    /**
     * Inlined rather than referencing {@code PluginJarFixture.SPI_VERSION}, and the reason is worth
     * stating precisely because an earlier version of this comment got it wrong.
     *
     * <p>It is NOT that a plugin can only see what its jar contains — this class implements
     * {@code DataSourcePlugin} and names {@code Version}, {@code Capability}, {@code HealthStatus} and
     * {@code PluginDescriptor}, all resolved from the PARENT, because {@code …datasource.spi} is
     * parent-pinned by design (plugin-host.md §Discovery).
     *
     * <p>The actual cause is package access: {@code PluginJarFixture} and its field are package-private,
     * and a class in {@code com.soliscode.webui.monolith} loaded by a different loader is in a different
     * RUNTIME package — which is what {@code IllegalAccessError: ... in unnamed module of loader 'app'}
     * reports. The lesson is narrower than "shade everything": a plugin may reference the pinned SPI
     * freely, and must not reach for package-private members of classes that merely share its package
     * name on another loader.
     *
     * <p>It must EQUAL the jar manifest's {@code SolisCode-SPI-Version}: discovery compares them with
     * {@code equals}, not for compatibility.
     */
    private static final Version SPI_VERSION = Version.of(0, 6, 0);   // = HostSpi.VERSION (PluginJarFixture)

    public DiscoverableTestPlugin() {
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), SPI_VERSION,
                Set.of(Capability.SNAPSHOT));
    }

    @Override
    public void init(final PluginContext context) {
    }

    @Override
    public void start() {
    }

    @Override
    public void stop() {
    }

    @Override
    public HealthStatus health() {
        return HealthStatus.up();
    }
}
