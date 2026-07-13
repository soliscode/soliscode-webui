package com.soliscode.webui.datasource.spi;

import java.util.Objects;
import java.util.Set;

/**
 * Static, self-describing metadata a {@link DataSourcePlugin} advertises (ADR-0009, plugin-spi.md).
 * {@link #capabilities()} is the single source of truth the host uses to route interactions; the
 * declared {@link #spiVersion()} drives load-time compatibility ({@link Version#isLoadableOn}).
 *
 * <p>The config-schema component of the full design (doc validation of {@code dataSource.config})
 * arrives with the Metadata Service; M1.5 descriptors carry identity, versions, and capabilities.
 *
 * <p>{@link #patchableConfigKeys()} (ADR-0021, O7) names the config keys a plugin can adopt live via
 * {@link DataSourcePlugin#reconfigure(Config)} without a restart; the Plugin Host hot-patches a config
 * change whose changed keys are all patchable and restarts the source otherwise (empty ⇒ any config
 * change restarts). Added in SPI 0.2; the 4-arg constructor keeps pre-0.2 plugins source-compatible.
 */
public record PluginDescriptor(String pluginId,
                               Version pluginVersion,
                               Version spiVersion,
                               Set<Capability> capabilities,
                               Set<String> patchableConfigKeys) {

    public PluginDescriptor {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(pluginVersion, "pluginVersion");
        Objects.requireNonNull(spiVersion, "spiVersion");
        Objects.requireNonNull(capabilities, "capabilities");
        Objects.requireNonNull(patchableConfigKeys, "patchableConfigKeys");
        if (pluginId.isBlank()) {
            throw new IllegalArgumentException("pluginId must not be blank");
        }
        if (capabilities.isEmpty()) {
            throw new IllegalArgumentException("a plugin must declare at least one capability");
        }
        capabilities = Set.copyOf(capabilities);
        patchableConfigKeys = Set.copyOf(patchableConfigKeys);
    }

    /** A descriptor with no hot-patchable config keys (any config change restarts the source). */
    public PluginDescriptor(final String id, final Version pluginVer, final Version spiVer,
            final Set<Capability> caps) {
        this(id, pluginVer, spiVer, caps, Set.of());
    }

    public boolean supports(final Capability capability) {
        return capabilities.contains(capability);
    }
}
