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
 * A plugin claiming an id the monolith BUNDLES, so the merge must refuse it.
 *
 * <p>This is also the proof that the merge is a merge: if discovery had replaced the registry the way
 * {@code loadPlugins} does, the bundled {@code soliscode.system} would no longer be there and this jar
 * would load without complaint. The refusal is only reachable because both sides are present.
 */
public final class CollidingTestPlugin implements DataSourcePlugin {

    /**
     * The bundled system source's id. A literal rather than a reference because
     * {@code SystemInfoPlugin.PLUGIN_ID} is private — so if that id ever changes, this test goes green
     * having stopped testing the collision. The assertion below names the id, which is the cheap guard.
     */
    public static final String PLUGIN_ID = "soliscode.system";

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

    public CollidingTestPlugin() {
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
