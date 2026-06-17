package com.soliscode.webui.plugin.host.discovery;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;

/**
 * Discovers data-source plugins under a directory (plugin-host.md §Discovery), with no
 * instantiation beyond a probe per plugin to read its descriptor. Each {@code *.jar} is treated as a
 * self-contained (shaded) plugin and gets its own {@link ChildFirstClassLoader}, so plugins are
 * isolated from each other while sharing the parent-pinned SPI and {@code webui-common} types with the
 * host.
 *
 * <p>For each jar the {@code SolisCode-SPI-Version} manifest header is checked against the host's SPI
 * compatibility policy <em>before</em> any plugin class is touched; an incompatible, malformed, or
 * missing header, an empty jar, or a duplicate {@code pluginId} across jars all fail loudly with a
 * {@link PluginLoadException} (a bad plugin set is an operator error caught at boot, not at first use).
 */
public final class PluginDiscovery {

    /** Jar manifest header carrying the SPI version a plugin was built against (doc 12, plugin-spi.md). */
    static final String SPI_VERSION_ATTRIBUTE = "SolisCode-SPI-Version";

    private static final System.Logger LOG = System.getLogger(PluginDiscovery.class.getName());

    private PluginDiscovery() {
    }

    /** Discover plugins in {@code pluginDir} against this host's SPI version. */
    public static PluginRegistry discover(final Path pluginDir) {
        return discover(pluginDir, HostSpi.VERSION, PluginDiscovery.class.getClassLoader());
    }

    /**
     * Discovery seam for tests: explicit host SPI version and parent classloader (which supplies the
     * shared SPI / {@code webui-common} types the child-first loaders pin).
     */
    static PluginRegistry discover(final Path pluginDir, final Version hostSpiVersion,
            final ClassLoader hostParent) {
        final Map<String, DiscoveredPlugin> byId = new LinkedHashMap<>();
        final Map<String, Path> jarById = new LinkedHashMap<>();
        final List<ChildFirstClassLoader> loaders = new ArrayList<>();
        try {
            for (final Path jar : listJars(pluginDir)) {
                loadJar(jar, hostSpiVersion, hostParent, byId, jarById, loaders);
            }
            return new PluginRegistry(byId);
        } catch (final RuntimeException failure) {
            // Discovery aborts on any bad jar; close the loaders opened so far so their jar handles
            // aren't leaked until GC. The success path keeps them open — the registry owns them, and
            // the host closes them when it unloads (a later slice).
            closeQuietly(loaders);
            throw failure;
        }
    }

    private static void closeQuietly(final List<ChildFirstClassLoader> loaders) {
        for (final ChildFirstClassLoader loader : loaders) {
            try {
                loader.close();
            } catch (final IOException e) {
                LOG.log(Level.WARNING, () -> "closing plugin loader after discovery failure", e);
            }
        }
    }

    private static List<Path> listJars(final Path pluginDir) {
        if (!Files.isDirectory(pluginDir)) {
            throw new PluginLoadException("plugin directory does not exist: " + pluginDir);
        }
        try (Stream<Path> entries = Files.list(pluginDir)) {
            return entries.filter(p -> p.getFileName().toString().endsWith(".jar")).sorted().toList();
        } catch (final IOException e) {
            throw new PluginLoadException("could not list plugin directory " + pluginDir, e);
        }
    }

    private static void loadJar(final Path jar, final Version hostSpiVersion, final ClassLoader hostParent,
            final Map<String, DiscoveredPlugin> byId, final Map<String, Path> jarById,
            final List<ChildFirstClassLoader> loaders) {
        final Version manifestSpi = readManifestSpiVersion(jar);
        if (!manifestSpi.isLoadableOn(hostSpiVersion)) {
            throw new PluginLoadException(name(jar) + ": SPI version " + manifestSpi
                    + " is not loadable on host SPI " + hostSpiVersion
                    + " (need same major and host minor ≥ plugin minor)");
        }
        final ChildFirstClassLoader loader =
                new ChildFirstClassLoader(new URL[] {toUrl(jar)}, hostParent);
        loaders.add(loader);
        final List<ServiceLoader.Provider<DataSourcePlugin>> providers;
        try {
            providers = ServiceLoader.load(DataSourcePlugin.class, loader).stream().toList();
        } catch (final ServiceConfigurationError e) {
            throw new PluginLoadException(name(jar) + ": invalid DataSourcePlugin service declaration", e);
        }
        int registered = 0;
        for (final ServiceLoader.Provider<DataSourcePlugin> provider : providers) {
            // Belt-and-suspenders against a host-classpath leak: the loader already scopes
            // META-INF/services to this jar (ChildFirstClassLoader#getResources), but only register
            // providers whose class actually belongs to this plugin's loader.
            if (provider.type().getClassLoader() != loader) {
                continue;
            }
            registerProvider(jar, provider, manifestSpi, byId, jarById);
            registered++;
        }
        if (registered == 0) {
            throw new PluginLoadException(name(jar)
                    + ": no DataSourcePlugin provider found (missing META-INF/services entry?)");
        }
    }

    private static void registerProvider(final Path jar,
            final ServiceLoader.Provider<DataSourcePlugin> provider, final Version manifestSpi,
            final Map<String, DiscoveredPlugin> byId, final Map<String, Path> jarById) {
        final DataSourcePlugin probe;
        try {
            probe = provider.get();
        } catch (final ServiceConfigurationError e) {
            throw new PluginLoadException(
                    name(jar) + ": could not construct " + provider.type().getName(), e);
        }
        final PluginDescriptor descriptor;
        try {
            descriptor = probe.descriptor();
        } catch (final RuntimeException e) {
            throw new PluginLoadException(
                    name(jar) + ": " + provider.type().getName() + ".descriptor() failed", e);
        }
        if (descriptor == null) {
            throw new PluginLoadException(
                    name(jar) + ": " + provider.type().getName() + ".descriptor() returned null");
        }
        // The manifest gated the load; the descriptor drives routing and the SPI spec declares the
        // version in both places — they must agree, or the jar is mis-packaged (manifest was already
        // checked loadable, so an equal descriptor version is loadable too).
        if (!descriptor.spiVersion().equals(manifestSpi)) {
            throw new PluginLoadException(name(jar) + ": plugin " + descriptor.pluginId()
                    + " manifest SPI version " + manifestSpi
                    + " disagrees with descriptor SPI version " + descriptor.spiVersion());
        }
        final String pluginId = descriptor.pluginId();
        final Path existing = jarById.get(pluginId);
        if (existing != null) {
            throw new PluginLoadException("duplicate pluginId '" + pluginId + "' declared in "
                    + name(existing) + " and " + name(jar));
        }
        byId.put(pluginId, new DiscoveredPlugin(descriptor, provider.type()));
        jarById.put(pluginId, jar);
        LOG.log(Level.INFO, () -> "discovered plugin " + pluginId + " " + descriptor.pluginVersion()
                + " (SPI " + descriptor.spiVersion() + ") from " + name(jar));
    }

    private static Version readManifestSpiVersion(final Path jar) {
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            final Manifest manifest = jarFile.getManifest();
            if (manifest == null) {
                throw new PluginLoadException(name(jar) + ": jar has no manifest");
            }
            final String raw = manifest.getMainAttributes().getValue(SPI_VERSION_ATTRIBUTE);
            if (raw == null || raw.isBlank()) {
                throw new PluginLoadException(
                        name(jar) + ": manifest is missing " + SPI_VERSION_ATTRIBUTE);
            }
            try {
                return Version.parse(raw.trim());
            } catch (final RuntimeException malformed) {
                throw new PluginLoadException(
                        name(jar) + ": unparseable " + SPI_VERSION_ATTRIBUTE + " '" + raw + "'", malformed);
            }
        } catch (final IOException e) {
            throw new PluginLoadException("could not read plugin jar " + jar, e);
        }
    }

    private static URL toUrl(final Path jar) {
        try {
            return jar.toUri().toURL();
        } catch (final MalformedURLException e) {
            throw new PluginLoadException("bad plugin jar path " + jar, e);
        }
    }

    private static String name(final Path jar) {
        return jar.getFileName().toString();
    }
}
