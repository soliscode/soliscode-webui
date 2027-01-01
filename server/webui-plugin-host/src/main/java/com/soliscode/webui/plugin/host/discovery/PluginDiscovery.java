/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.call.PluginCall;

/**
 * Discovers plugins under a directory (plugin-host.md §Discovery), with no instantiation beyond one
 * probe per plugin class to read its descriptor. Each {@code *.jar} is treated as a self-contained
 * (shaded) plugin and gets its own {@link ChildFirstClassLoader}, so plugins are isolated from each
 * other while sharing the parent-pinned SPI and {@code webui-common} types with the host.
 *
 * <p><strong>Two SPIs, gated independently</strong> (ADR-0029 §8). A jar may serve data
 * ({@link DataSourcePlugin}), actions ({@link ActionPlugin}), or both, and each carries its own
 * manifest header — {@code SolisCode-SPI-Version} and {@code SolisCode-Action-SPI-Version} — checked
 * against its own host version <em>before</em> any plugin class is touched. A header is required if
 * and only if the matching {@code META-INF/services} file is present, so a mis-packaged jar (a service
 * file with no header, or a header promising an SPI the jar does not implement) fails at boot rather
 * than at the first request that needs it.
 *
 * <p>A jar with the pre-1.0 action service file, an incompatible, malformed, or missing header, a jar
 * serving neither SPI, or a duplicate {@code pluginId} all fail loudly with a {@link PluginLoadException}
 * (a bad plugin set is an operator error caught at boot, not at first use).
 */
public final class PluginDiscovery {

    /** Jar manifest header carrying the DATA-SOURCE SPI version a plugin was built against. */
    static final String SPI_VERSION_ATTRIBUTE = "SolisCode-SPI-Version";

    /** Jar manifest header carrying the ACTION SPI version a plugin was built against (ADR-0029 §8). */
    static final String ACTION_SPI_VERSION_ATTRIBUTE = "SolisCode-Action-SPI-Version";

    /**
     * Where an action plugin built before action SPI 1.0.0 registered itself, when {@code ActionPlugin}
     * was in {@code com.soliscode.webui.plugin.spi} (ADR-0029's #355 amendment). Such a jar is refused
     * anyway, but by a header/service-file rule whose message points at a packaging mistake; this one
     * names the rebuild. It can go at the action SPI's next major.
     */
    static final String PRE_1_0_ACTION_SERVICE_FILE =
            "META-INF/services/com.soliscode.webui.plugin.spi.ActionPlugin";

    private static final String DATA_SERVICE_FILE =
            "META-INF/services/" + DataSourcePlugin.class.getName();

    private static final String ACTION_SERVICE_FILE =
            "META-INF/services/" + ActionPlugin.class.getName();

    private static final System.Logger LOG = System.getLogger(PluginDiscovery.class.getName());

    private PluginDiscovery() {
    }

    /**
     * Discover plugins in {@code pluginDir} against this host's SPI versions.
     *
     * @param pluginDir the directory whose {@code *.jar} files are the plugins
     * @return the registry of every plugin found, each behind its own child-first loader
     * @throws PluginLoadException when the path is empty or not a directory, or any jar is bad (see the class
     *                             description); the loaders opened so far are closed
     */
    public static PluginRegistry discover(final Path pluginDir) {
        return discover(pluginDir, HostSpi.VERSION, HostSpi.ACTION_VERSION,
                PluginDiscovery.class.getClassLoader());
    }

    /**
     * Discovery seam for tests: explicit host SPI versions and parent classloader (which supplies the
     * shared SPI / {@code webui-common} types the child-first loaders pin).
     */
    static PluginRegistry discover(final Path pluginDir, final Version hostSpiVersion,
            final Version hostActionVersion, final ClassLoader hostParent) {
        final Map<String, DiscoveredPlugin> byId = new LinkedHashMap<>();
        final Map<String, Path> jarById = new LinkedHashMap<>();
        final List<ChildFirstClassLoader> loaders = new ArrayList<>();
        try {
            for (final Path jar : listJars(pluginDir)) {
                loadJar(jar, hostSpiVersion, hostActionVersion, hostParent, byId, jarById, loaders);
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
        if (pluginDir.toString().isEmpty()) {
            // Path.of("") is the process WORKING DIRECTORY, and Files.isDirectory(Path.of("")) is true —
            // so without this an empty configured value silently scans wherever the server happens to have
            // been started from and loads whatever *.jar is lying there. Refused here rather than only in
            // each caller: the monolith and the adapter both guard their own property, and a guard every
            // caller must remember is one a new caller will not.
            throw new PluginLoadException(
                    "plugin directory is empty: an empty path resolves to the working directory");
        }
        if (!Files.isDirectory(pluginDir)) {
            // Two different operator mistakes, and "does not exist" sent the second one looking in the
            // wrong place: a path that IS there but is a file is a misconfigured property, not a
            // missing deployment step.
            throw new PluginLoadException(Files.exists(pluginDir)
                    ? "plugin directory is not a directory: " + pluginDir
                    : "plugin directory does not exist: " + pluginDir);
        }
        try (Stream<Path> entries = Files.list(pluginDir)) {
            return entries.filter(p -> name(p).endsWith(".jar")).sorted().toList();
        } catch (final IOException e) {
            throw new PluginLoadException("could not list plugin directory " + pluginDir, e);
        }
    }

    private static void loadJar(final Path jar, final Version hostSpiVersion,
            final Version hostActionVersion, final ClassLoader hostParent,
            final Map<String, DiscoveredPlugin> byId, final Map<String, Path> jarById,
            final List<ChildFirstClassLoader> loaders) {
        final JarGates gates = readGates(jar);
        final Version dataSpi = gates.dataSpi();
        if (dataSpi != null && !dataSpi.isLoadableOn(hostSpiVersion)) {
            throw new PluginLoadException(name(jar) + ": SPI version " + dataSpi
                    + " is not loadable on host SPI " + hostSpiVersion
                    + " (need same major and host minor ≥ plugin minor)");
        }
        final Version actionSpi = gates.actionSpi();
        if (actionSpi != null && !actionSpi.isLoadableOn(hostActionVersion)) {
            throw new PluginLoadException(name(jar) + ": action SPI version " + actionSpi
                    + " is not loadable on host action SPI " + hostActionVersion
                    + " (need same major and host minor ≥ plugin minor)");
        }
        final ChildFirstClassLoader loader =
                new ChildFirstClassLoader(new URL[] {toUrl(jar)}, hostParent);
        loaders.add(loader);
        // Group by CLASS before constructing anything: a class listed in both service files must
        // become ONE plugin with one lifecycle, not two objects that each think they own its state.
        //
        // PER SPI, then unioned. Checking only that the union is non-empty would let a jar ship an
        // empty (or comment-only, or host-classpath-only) service file for one SPI alongside a real
        // one for the other, pass the header gate, and load as if it had never promised the first —
        // which is the same silence the header/service-file iff-rule exists to break. A jar that says
        // it serves an SPI must have a provider for it.
        final Set<Class<? extends Plugin>> classes = new LinkedHashSet<>();
        if (gates.servesData()) {
            classes.addAll(requireProviders(jar, loader, DataSourcePlugin.class));
        }
        if (gates.servesActions()) {
            classes.addAll(requireProviders(jar, loader, ActionPlugin.class));
        }
        if (classes.isEmpty()) {
            throw new PluginLoadException(name(jar)
                    + ": no plugin provider found (missing META-INF/services entry?)");
        }
        for (final Class<? extends Plugin> pluginClass : classes) {
            register(jar, pluginClass, gates, byId, jarById);
        }
    }

    /** The providers a jar declares for one SPI — at least one, since it declared that SPI at all. */
    private static <T extends Plugin> List<Class<? extends Plugin>> requireProviders(final Path jar,
            final ChildFirstClassLoader loader, final Class<T> service) {
        final List<Class<? extends Plugin>> classes = providerClasses(jar, loader, service);
        if (classes.isEmpty()) {
            throw new PluginLoadException(name(jar) + ": declares a " + service.getSimpleName()
                    + " service file but provides no " + service.getSimpleName());
        }
        return classes;
    }

    private static <T extends Plugin> List<Class<? extends Plugin>> providerClasses(final Path jar,
            final ChildFirstClassLoader loader, final Class<T> service) {
        final List<ServiceLoader.Provider<T>> providers;
        try {
            providers = ServiceLoader.load(service, loader).stream().toList();
        } catch (final ServiceConfigurationError e) {
            throw new PluginLoadException(
                    name(jar) + ": invalid " + service.getSimpleName() + " service declaration", e);
        }
        final List<Class<? extends Plugin>> classes = new ArrayList<>();
        for (final ServiceLoader.Provider<T> provider : providers) {
            // Belt-and-suspenders against a host-classpath leak: the loader already scopes
            // META-INF/services to this jar (ChildFirstClassLoader#getResources), but only register
            // providers whose class actually belongs to this plugin's loader.
            if (provider.type().getClassLoader() == loader) {
                classes.add(provider.type());
            }
        }
        return classes;
    }

    private static void register(final Path jar, final Class<? extends Plugin> pluginClass,
            final JarGates gates, final Map<String, DiscoveredPlugin> byId,
            final Map<String, Path> jarById) {
        final Plugin probe = DiscoveredPlugin.construct(pluginClass, pluginClass.getName());
        final PluginDescriptor descriptor;
        try {
            // Under the plugin's loader like every other crossing (#221): this one runs during
            // DISCOVERY, before the host holds an instance, so a descriptor() that touches a bundled
            // class would fail at boot rather than at first use.
            descriptor = PluginCall.call(probe, probe::descriptor);
        } catch (final RuntimeException e) {
            throw new PluginLoadException(
                    name(jar) + ": " + pluginClass.getName() + ".descriptor() failed", e);
        }
        if (descriptor == null) {
            throw new PluginLoadException(
                    name(jar) + ": " + pluginClass.getName() + ".descriptor() returned null");
        }
        final DiscoveredPlugin discovered = new DiscoveredPlugin(descriptor, pluginClass);
        checkVersion(jar, pluginClass, "SPI", discovered.servesData(), descriptor.spiVersion(),
                gates.dataSpi());
        checkVersion(jar, pluginClass, "action SPI", discovered.servesActions(),
                descriptor.actionSpiVersion(), gates.actionSpi());
        final String pluginId = descriptor.pluginId();
        final Path existing = jarById.get(pluginId);
        if (existing != null) {
            throw new PluginLoadException("duplicate pluginId '" + pluginId + "' declared in "
                    + name(existing) + " and " + name(jar));
        }
        byId.put(pluginId, discovered);
        jarById.put(pluginId, jar);
        LOG.log(Level.INFO, () -> "discovered plugin " + pluginId + " " + descriptor.pluginVersion()
                + " serving " + roles(discovered) + " from " + name(jar));
    }

    /**
     * Reconcile one SPI across the three places it is stated: the class (does it implement the
     * interface), the descriptor (what version does it claim), and the manifest (what the jar was
     * built against). All three must agree or the jar is mis-packaged — and each disagreement is a
     * different operator mistake, so each gets its own message.
     */
    private static void checkVersion(final Path jar, final Class<?> pluginClass, final String label,
            final boolean implemented, final @Nullable Version declared, final @Nullable Version manifest) {
        if (!implemented) {
            if (declared != null) {
                throw new PluginLoadException(name(jar) + ": " + pluginClass.getName()
                        + " declares " + label + " version " + declared
                        + " but does not implement that interface");
            }
            return;
        }
        if (declared == null) {
            throw new PluginLoadException(name(jar) + ": " + pluginClass.getName()
                    + " implements the " + label + " but its descriptor declares no version for it");
        }
        if (manifest == null) {
            // Unreachable via a service file (the manifest gate demands a header when one is
            // present), but reachable by a class implementing an SPI it never registered a service
            // file for — which means it also never passed that SPI's version gate.
            throw new PluginLoadException(name(jar) + ": " + pluginClass.getName()
                    + " implements the " + label + " but the jar declares no " + label + " version");
        }
        if (!declared.equals(manifest)) {
            throw new PluginLoadException(name(jar) + ": plugin " + pluginClass.getName()
                    + " manifest " + label + " version " + manifest
                    + " disagrees with descriptor " + label + " version " + declared);
        }
    }

    private static String roles(final DiscoveredPlugin plugin) {
        if (plugin.servesData() && plugin.servesActions()) {
            return "data (SPI " + plugin.descriptor().spiVersion() + ") + actions (SPI "
                    + plugin.descriptor().actionSpiVersion() + ")";
        }
        return plugin.servesData()
                ? "data (SPI " + plugin.descriptor().spiVersion() + ")"
                : "actions (SPI " + plugin.descriptor().actionSpiVersion() + ")";
    }

    /**
     * What a jar says about itself before any of its classes are loaded: a version per SPI, and which
     * service files it actually ships.
     *
     * @param dataSpi the data-source SPI version, or null if the jar declares none
     * @param actionSpi the action SPI version, or null if the jar declares none
     * @param servesData whether the jar ships a {@code DataSourcePlugin} service file
     * @param servesActions whether the jar ships an {@code ActionPlugin} service file
     */
    private record JarGates(@Nullable Version dataSpi, @Nullable Version actionSpi, boolean servesData,
            boolean servesActions) { }

    private static JarGates readGates(final Path jar) {
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            final Manifest manifest = jarFile.getManifest();
            if (manifest == null) {
                throw new PluginLoadException(name(jar) + ": jar has no manifest");
            }
            // First, before the iff-rule below would refuse the jar with a message about its packaging.
            if (jarFile.getEntry(PRE_1_0_ACTION_SERVICE_FILE) != null) {
                throw new PluginLoadException(name(jar) + ": built against the action SPI before 1.0.0 (it ships "
                        + PRE_1_0_ACTION_SERVICE_FILE + "): rebuild it against webui-datasource-spi, with the service "
                        + "file at " + ACTION_SERVICE_FILE + ", declaring " + ACTION_SPI_VERSION_ATTRIBUTE + " "
                        + HostSpi.ACTION_VERSION);
            }
            final boolean servesData = jarFile.getEntry(DATA_SERVICE_FILE) != null;
            final boolean servesActions = jarFile.getEntry(ACTION_SERVICE_FILE) != null;
            if (!servesData && !servesActions) {
                throw new PluginLoadException(name(jar)
                        + ": no plugin provider found (missing META-INF/services entry?)");
            }
            final Version dataSpi = version(jar, manifest, SPI_VERSION_ATTRIBUTE, servesData);
            final Version actionSpi =
                    version(jar, manifest, ACTION_SPI_VERSION_ATTRIBUTE, servesActions);
            return new JarGates(dataSpi, actionSpi, servesData, servesActions);
        } catch (final IOException e) {
            throw new PluginLoadException("could not read plugin jar " + jar, e);
        }
    }

    /**
     * Read one SPI header. The header and its service file are required TOGETHER: a service file with
     * no header would load an ungated plugin, and a header with no service file is a jar that will
     * never provide what it promises — both are packaging bugs the operator should hear about now.
     *
     * @return the declared version, or null when the jar declares none and ships no service file for it
     */
    private static @Nullable Version version(final Path jar, final Manifest manifest, final String attribute,
            final boolean required) {
        final String raw = manifest.getMainAttributes().getValue(attribute);
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw new PluginLoadException(name(jar) + ": manifest is missing " + attribute);
            }
            return null;
        }
        if (!required) {
            throw new PluginLoadException(name(jar) + ": manifest declares " + attribute + " '"
                    + raw.trim() + "' but the jar ships no matching META-INF/services file");
        }
        try {
            return Version.parse(raw.trim());
        } catch (final RuntimeException malformed) {
            throw new PluginLoadException(
                    name(jar) + ": unparseable " + attribute + " '" + raw + "'", malformed);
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
        return Objects.requireNonNull(jar.getFileName(), "a listed jar has a name").toString();
    }
}
