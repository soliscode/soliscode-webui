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
     * Inlined rather than referencing {@code PluginJarFixture.SPI_VERSION}, and the reason is the
     * feature under test: this class is loaded from the JAR by the host's child-first loader, so it can
     * only see what the jar contains. Referencing a classpath-only helper produced
     * {@code IllegalAccessError: ... is in unnamed module of loader 'app'} at discovery — the isolation
     * working exactly as designed. A plugin must be self-contained; that is what shading is for.
     *
     * <p>It must EQUAL the jar manifest's {@code SolisCode-SPI-Version}: discovery compares them with
     * {@code equals}, not for compatibility.
     */
    private static final Version SPI_VERSION = Version.of(0, 5, 0);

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
