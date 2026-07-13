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

    /** The SPI contract version this host supports (0.2 adds patchable-config / reconfigure, ADR-0021). */
    public static final Version VERSION = Version.of(0, 2, 0);

    private HostSpi() {
    }
}
