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
 */
public record PluginDescriptor(String pluginId,
                               Version pluginVersion,
                               Version spiVersion,
                               Set<Capability> capabilities) {

    public PluginDescriptor {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(pluginVersion, "pluginVersion");
        Objects.requireNonNull(spiVersion, "spiVersion");
        Objects.requireNonNull(capabilities, "capabilities");
        if (pluginId.isBlank()) {
            throw new IllegalArgumentException("pluginId must not be blank");
        }
        if (capabilities.isEmpty()) {
            throw new IllegalArgumentException("a plugin must declare at least one capability");
        }
        capabilities = Set.copyOf(capabilities);
    }

    public boolean supports(final Capability capability) {
        return capabilities.contains(capability);
    }
}
