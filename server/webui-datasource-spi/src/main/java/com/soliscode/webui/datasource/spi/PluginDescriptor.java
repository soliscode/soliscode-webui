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
                               Set<String> patchableConfigKeys,
                               Version actionSpiVersion,
                               Set<String> supportedParams,
                               Set<String> entitlementParams) {

    /**
     * The pre-ADR-0035 shape, kept so every existing plugin compiles and behaves identically: a
     * plugin that declares no params supports none, and none of them are entitlement-bearing.
     *
     * @param id            the plugin id
     * @param version       the plugin's own version
     * @param spi           the datasource SPI version it was built against
     * @param caps          the capabilities it hosts
     * @param patchableKeys config keys it can hot-patch
     * @param actionSpi     the action SPI version, or null if it implements none
     */
    public PluginDescriptor(final String id, final Version version, final Version spi,
            final Set<Capability> caps, final Set<String> patchableKeys, final Version actionSpi) {
        this(id, version, spi, caps, patchableKeys, actionSpi, Set.of(), Set.of());
    }

    public PluginDescriptor {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(supportedParams, "supportedParams");
        Objects.requireNonNull(entitlementParams, "entitlementParams");
        supportedParams = Set.copyOf(supportedParams);
        entitlementParams = Set.copyOf(entitlementParams);
        if (!supportedParams.containsAll(entitlementParams)) {
            // An entitlement-bearing param the plugin does not otherwise support is a declaration
            // that can never fire — and the rule it exists to enforce would silently not apply.
            throw new IllegalArgumentException(
                    "entitlementParams must be a subset of supportedParams: " + entitlementParams
                            + " vs " + supportedParams);
        }
        Objects.requireNonNull(pluginVersion, "pluginVersion");
        Objects.requireNonNull(capabilities, "capabilities");
        Objects.requireNonNull(patchableConfigKeys, "patchableConfigKeys");
        if (pluginId.isBlank()) {
            throw new IllegalArgumentException("pluginId must not be blank");
        }
        // VERSIONS ARE PER INTERFACE (ADR-0029 §8). A null one means "implements no such SPI", so a
        // data-source-only plugin carries no action version and an action-only plugin carries no
        // data-source version — but a descriptor claiming NEITHER describes nothing.
        if (spiVersion == null && actionSpiVersion == null) {
            throw new IllegalArgumentException(
                    "a plugin must declare at least one SPI version (spiVersion or actionSpiVersion)");
        }
        // `capabilities` enumerates interaction shapes WITHIN the data-source SPI, so it is required
        // only of a plugin that implements one. An action-only plugin has none, and requiring a
        // placebo capability from it would re-create the conflation this SPI exists to remove.
        if (spiVersion != null && capabilities.isEmpty()) {
            throw new IllegalArgumentException(
                    "a data-source plugin must declare at least one capability");
        }
        // ...and the inverse, which is the half that keeps the rule from being decorative. A
        // capability is a DATA-SOURCE interaction shape, so a descriptor claiming SUBSCRIBE while
        // implementing no data-source SPI is a contradiction — and one the host would route on.
        if (spiVersion == null && !capabilities.isEmpty()) {
            throw new IllegalArgumentException(
                    "capabilities describe the data-source SPI; a plugin that implements none has none");
        }
        capabilities = Set.copyOf(capabilities);
        patchableConfigKeys = Set.copyOf(patchableConfigKeys);
    }

    /** A descriptor with no hot-patchable config keys (any config change restarts the source). */
    public PluginDescriptor(final String id, final Version pluginVer, final Version spiVer,
            final Set<Capability> caps) {
        this(id, pluginVer, spiVer, caps, Set.of(), null);
    }

    /** The pre-ADR-0029 five-arg shape: a data-source plugin implementing no action SPI. */
    public PluginDescriptor(final String id, final Version pluginVer, final Version spiVer,
            final Set<Capability> caps, final Set<String> patchable) {
        this(id, pluginVer, spiVer, caps, patchable, null);
    }

    /** An ACTION-ONLY plugin: no data-source SPI, and therefore no capabilities. */
    public static PluginDescriptor forActions(final String id, final Version pluginVer,
            final Version actionSpiVer) {
        return new PluginDescriptor(id, pluginVer, null, Set.of(), Set.of(), actionSpiVer);
    }

    public boolean supports(final Capability capability) {
        return capabilities.contains(capability);
    }

    /** Whether this plugin implements the data-source SPI at all. */
    public boolean servesData() {
        return spiVersion != null;
    }

    /** Whether this plugin implements the action SPI at all. */
    public boolean servesActions() {
        return actionSpiVersion != null;
    }
}
