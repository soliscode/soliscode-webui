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
