package com.soliscode.webui.datasource.spi;

import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;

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
 *
 * <p>Versions are per interface (ADR-0029 §8): {@link #spiVersion()} is null for an action-only
 * plugin ({@link #forActions}), and {@link #actionSpiVersion()} is null for a plugin that implements
 * no action SPI. At least one of the two is non-null.
 */
public record PluginDescriptor(String pluginId,
                               Version pluginVersion,
                               @Nullable Version spiVersion,
                               Set<Capability> capabilities,
                               Set<String> patchableConfigKeys,
                               @Nullable Version actionSpiVersion,
                               Set<String> supportedParams,
                               Set<String> entitlementParams) {

    /**
     * In {@link #supportedParams()}: this plugin's params are named by its CONFIG, not by its code
     * (#318, plugin-spi.md). The descriptor is read at discovery, before {@code init} and before any
     * source's config exists, so a plugin that serves whatever endpoints an operator configures cannot
     * list its params here. It declares this instead, and the host's undeclared-param refusal passes
     * every param id for it.
     *
     * <p><strong>What that hands to the plugin:</strong> the check the host can no longer make. Every
     * read must refuse a scope it cannot honour wholly, and nothing it fills in itself may relabel a row
     * (the ingest guard compares a row's param columns, so a column the plugin copied from the scope
     * always passes). And since such a plugin names no params, it names no entitlement-bearing ones
     * either: {@code "*"} in {@link #entitlementParams()} is refused below.
     *
     * <p>An element of the existing set rather than a new component, so the canonical constructor is
     * unchanged, and a host older than SPI 0.6 compares param ids against the literal {@code "*"},
     * matches none, and refuses the source: it fails closed. A scope param id is an identifier
     * ({@code MetadataIds}), so no real param is named {@code *}.
     */
    public static final String ANY_PARAM = "*";

    /**
     * The pre-ADR-0035 shape, kept so every existing plugin compiles and behaves identically: a
     * plugin that declares no params supports none, and none of them are entitlement-bearing.
     *
     * @param id            the plugin id
     * @param version       the plugin's own version
     * @param spi           the datasource SPI version it was built against, or null if it implements
     *                      none (an action-only plugin)
     * @param caps          the capabilities it hosts
     * @param patchableKeys config keys it can hot-patch
     * @param actionSpi     the action SPI version, or null if it implements none
     */
    public PluginDescriptor(final String id, final Version version, final @Nullable Version spi,
            final Set<Capability> caps, final Set<String> patchableKeys,
            final @Nullable Version actionSpi) {
        this(id, version, spi, caps, patchableKeys, actionSpi, Set.of(), Set.of());
    }

    public PluginDescriptor {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(supportedParams, "supportedParams");
        Objects.requireNonNull(entitlementParams, "entitlementParams");
        supportedParams = Set.copyOf(supportedParams);
        entitlementParams = Set.copyOf(entitlementParams);
        if (entitlementParams.contains(ANY_PARAM)) {
            // "Every param decides whose data this is" names nothing the host could check, and the
            // §6 refusal it would stand for could never fire against a document.
            throw new IllegalArgumentException(
                    "entitlementParams names params; '" + ANY_PARAM + "' is not one");
        }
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

    /** Whether a table of this plugin may declare param {@code id}: named, or {@link #ANY_PARAM}. */
    public boolean supportsParam(final String id) {
        return supportedParams.contains(id) || supportedParams.contains(ANY_PARAM);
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
