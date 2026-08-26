package com.soliscode.webui.plugin.host.discovery;

import com.soliscode.webui.datasource.spi.Version;

/**
 * The data-source SPI contract version this host implements (plugin-spi.md §SPI versioning). A plugin
 * declares the SPI {@code major.minor} it was built against (jar manifest {@code SolisCode-SPI-Version}
 * and {@link com.soliscode.webui.datasource.spi.PluginDescriptor#spiVersion()}); discovery loads it only
 * if {@link Version#isLoadableOn(Version)} holds against this value — same major, host minor ≥ plugin
 * minor.
 *
 * <p>This tracks the {@code webui-datasource-spi} contract, not the artifact's build version; bump it in
 * lockstep when the SPI evolves (additive → minor, breaking → major).
 */
public final class HostSpi {

    /** The DATA-SOURCE SPI version this host supports (0.2 adds patchable-config / reconfigure, ADR-0021). */
    public static final Version VERSION = Version.of(0, 2, 0);

    /**
     * The ACTION SPI version this host supports (ADR-0029 §8, #148).
     *
     * <p>Separate from {@link #VERSION} because versioning is per interface: a bump to one must not
     * invalidate a plugin's other half. A data-source-only plugin never sees this number, and an
     * action-only plugin never sees the other.
     */
    public static final Version ACTION_VERSION = Version.of(0, 1, 0);

    private HostSpi() {
    }
}
