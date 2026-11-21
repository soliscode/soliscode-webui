/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * Builds real plugin jars at test time so classloader isolation can be exercised end-to-end (two jars
 * defining the same class name must stay distinct — plugin-host.md §Testing). A jar carries a generated
 * plugin class compiled against the SPI on the test classpath, a manifest header per SPI it implements,
 * and the matching {@code META-INF/services} provider entries.
 *
 * <p>Since ADR-0029 §8 a jar may implement the data-source SPI, the action SPI, or both, and each half
 * is independently mis-packageable. {@link #builder} exposes every half separately — which interfaces
 * the CLASS implements, what the DESCRIPTOR claims, what the MANIFEST says, and which SERVICE FILES
 * ship — because discovery's job is to reconcile exactly those four, and a helper that kept them in
 * step could not express the jars it must reject.
 */
final class PluginJars {

    static final String DATA_SERVICE = "com.soliscode.webui.datasource.spi.DataSourcePlugin";

    static final String ACTION_SERVICE = "com.soliscode.webui.datasource.spi.ActionPlugin";

    private PluginJars() {
    }

    /**
     * A compiled data-source plugin jar. {@code className} is the fully-qualified generated class;
     * reusing the same {@code className} across two jars (different {@code pluginId}) is the isolation
     * test. {@code marker} is returned by a generated {@code marker()} method so behavioral divergence
     * is observable.
     */
    static Path compiledPlugin(final Path dir, final String fileName, final String className,
            final String pluginId, final String spiVersion, final String marker) {
        return builder(dir, fileName).className(className).pluginId(pluginId)
                .dataSpi(spiVersion).marker(marker).build();
    }

    /**
     * Full control over the data half: a separate manifest vs descriptor SPI version (to probe the
     * post-load descriptor cross-check) and a constructor that throws (to probe instantiation failure
     * at discovery).
     */
    static Path compiledPlugin(final Path dir, final String fileName, final String className,
            final String pluginId, final String manifestSpiVersion, final String descriptorSpiVersion,
            final String marker, final boolean throwOnConstruct) {
        final Builder builder = builder(dir, fileName).className(className).pluginId(pluginId)
                .dataSpi(manifestSpiVersion).descriptorDataSpi(descriptorSpiVersion).marker(marker);
        if (throwOnConstruct) {
            builder.throwOnConstruct();
        }
        return builder.build();
    }

    /**
     * A jar with a manifest and a service entry but no compiled class — for asserting the manifest SPI
     * gate runs before any plugin class is touched, and that a service entry naming a missing class is
     * reported, not silently ignored. {@code serviceClassName} may be null/blank to omit the entry.
     */
    static Path rawJar(final Path dir, final String fileName, final String spiVersion,
            final String serviceClassName) {
        final Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes()
                .put(new Attributes.Name(PluginDiscovery.SPI_VERSION_ATTRIBUTE), spiVersion);
        final Path jar = dir.resolve(fileName);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            if (serviceClassName != null && !serviceClassName.isBlank()) {
                writeServiceEntry(out, DATA_SERVICE, serviceClassName);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("building raw jar " + jar, e);
        }
        return jar;
    }

    /** A jar with a service entry but no {@code SolisCode-SPI-Version} manifest header. */
    static Path jarWithoutSpiHeader(final Path dir, final String fileName, final String serviceClassName) {
        final Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        final Path jar = dir.resolve(fileName);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            writeServiceEntry(out, DATA_SERVICE, serviceClassName);
        } catch (final IOException e) {
            throw new UncheckedIOException("building jar " + jar, e);
        }
        return jar;
    }

    static Builder builder(final Path dir, final String fileName) {
        return new Builder(dir, fileName);
    }

    /**
     * The four things discovery reconciles, each settable on its own: what the class implements, what
     * the descriptor declares, what the manifest headers say, and which service files ship.
     */
    static final class Builder {

        private final Path dir;
        private final String fileName;
        private String className = "acme.gen.GenPlugin";
        private String pluginId = "acme.gen";
        private String marker = "gen";
        private boolean throwOnConstruct;
        private boolean implementsData = true;
        private boolean implementsActions;
        private String manifestDataSpi = "0.1.0";
        private String manifestActionSpi;
        private String descriptorDataSpi;
        private String descriptorActionSpi;
        private boolean descriptorActionSpiSet;
        private Boolean actionServiceFile;
        private boolean emptyActionService;
        private boolean preOneActionService;
        private String extraServiceClassName;
        private final List<String> bundledClasses = new ArrayList<>();

        private Builder(final Path jarDir, final String jarFileName) {
            this.dir = jarDir;
            this.fileName = jarFileName;
        }

        Builder className(final String value) {
            this.className = value;
            return this;
        }

        Builder pluginId(final String value) {
            this.pluginId = value;
            return this;
        }

        Builder marker(final String value) {
            this.marker = value;
            return this;
        }

        Builder throwOnConstruct() {
            this.throwOnConstruct = true;
            return this;
        }

        /** Implement the data-source SPI at {@code version}, declared in both manifest and descriptor. */
        Builder dataSpi(final String version) {
            this.implementsData = true;
            this.manifestDataSpi = version;
            return this;
        }

        /** Implement the action SPI at {@code version}, declared in both manifest and descriptor. */
        Builder actionSpi(final String version) {
            this.implementsActions = true;
            this.manifestActionSpi = version;
            return this;
        }

        /** Implement neither the interface nor declare anything for the data-source SPI. */
        Builder noData() {
            this.implementsData = false;
            this.manifestDataSpi = null;
            this.descriptorDataSpi = null;
            return this;
        }

        /** Override what the DESCRIPTOR claims, independent of the manifest and the class. */
        Builder descriptorDataSpi(final String version) {
            this.descriptorDataSpi = version;
            return this;
        }

        /** What the DESCRIPTOR claims for the action SPI — including {@code null}, which is a case. */
        Builder descriptorActionSpi(final String version) {
            this.descriptorActionSpi = version;
            this.descriptorActionSpiSet = true;
            return this;
        }

        /** Override what the MANIFEST says, independent of the descriptor and the class. */
        Builder manifestActionSpi(final String version) {
            this.manifestActionSpi = version;
            return this;
        }

        /** Ship (or suppress) the action service file, independent of what the class implements. */
        Builder actionServiceFile(final boolean present) {
            this.actionServiceFile = present;
            return this;
        }

        /**
         * Ship an action service file that names NOBODY — a real shape (an empty file, a file of only
         * comments, a file naming a class the plugin's loader does not own) that promises the SPI and
         * provides none of it.
         */
        Builder emptyActionServiceFile() {
            this.actionServiceFile = true;
            this.emptyActionService = true;
            return this;
        }

        /**
         * Register the action provider where a jar built before action SPI 1.0.0 did, under
         * {@code com.soliscode.webui.plugin.spi.ActionPlugin}, instead of the current service file.
         */
        Builder preOneActionServiceFile() {
            this.actionServiceFile = false;
            this.preOneActionService = true;
            return this;
        }

        /**
         * Bundle the host's own copy of an SPI class INTO the jar — what a badly shaded plugin does.
         * Under child-first loading an unpinned copy shadows the host's, and every cast across the
         * boundary fails; this is how the parent-pinning policy is proved rather than assumed.
         */
        Builder bundleSpiClass(final String binaryName) {
            this.bundledClasses.add(binaryName);
            return this;
        }

        /** A SECOND compiled provider in the same jar, declaring the same {@code pluginId}. */
        Builder secondProvider(final String otherClassName) {
            this.extraServiceClassName = otherClassName;
            return this;
        }

        Path build() {
            final String descriptorData =
                    descriptorDataSpi != null ? descriptorDataSpi : manifestDataSpi;
            final String descriptorAction = descriptorActionSpiSet ? descriptorActionSpi : manifestActionSpi;
            final Path classesDir = compile(dir, className, pluginId, implementsData, implementsActions,
                    descriptorData, descriptorAction, marker, throwOnConstruct);
            final Manifest manifest = manifest();
            final Path secondClassesDir = extraServiceClassName == null ? null
                    : compile(dir, extraServiceClassName, pluginId, implementsData, implementsActions,
                            descriptorData, descriptorAction, marker, throwOnConstruct);
            final Path jar = dir.resolve(fileName);
            try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                writeCompiledClasses(out, classesDir);
                if (secondClassesDir != null) {
                    writeCompiledClasses(out, secondClassesDir);
                }
                for (final String bundled : bundledClasses) {
                    writeHostClassCopy(out, bundled);
                }
                writeServiceEntries(out);
            } catch (final IOException e) {
                throw new UncheckedIOException("building plugin jar " + jar, e);
            }
            return jar;
        }

        /** The manifest: the version attributes the manifest is set to declare, and only those. */
        private Manifest manifest() {
            final Manifest manifest = new Manifest();
            final Attributes main = manifest.getMainAttributes();
            main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
            if (manifestDataSpi != null) {
                main.put(new Attributes.Name(PluginDiscovery.SPI_VERSION_ATTRIBUTE), manifestDataSpi);
            }
            if (manifestActionSpi != null) {
                main.put(new Attributes.Name(PluginDiscovery.ACTION_SPI_VERSION_ATTRIBUTE),
                        manifestActionSpi);
            }
            return manifest;
        }

        /** The service files the builder is set to ship: data, action (current or pre-1.0), each or none. */
        private void writeServiceEntries(final JarOutputStream out) throws IOException {
            if (implementsData) {
                writeServiceEntry(out, DATA_SERVICE, className, extraServiceClassName);
            }
            if (actionServiceFile != null ? actionServiceFile : implementsActions) {
                writeServiceEntry(out, ACTION_SERVICE, emptyActionService ? null : className);
            }
            if (preOneActionService) {
                writeServiceEntry(out, "com.soliscode.webui.plugin.spi.ActionPlugin", className);
            }
        }
    }

    private static Path compile(final Path workDir, final String className, final String pluginId,
            final boolean implementsData, final boolean implementsActions, final String dataSpiVersion,
            final String actionSpiVersion, final String marker, final boolean throwOnConstruct) {
        final int lastDot = className.lastIndexOf('.');
        final String pkg = lastDot < 0 ? "" : className.substring(0, lastDot);
        final String simple = className.substring(lastDot + 1);
        final String source = generateSource(pkg, simple, pluginId, implementsData, implementsActions,
                dataSpiVersion, actionSpiVersion, marker, throwOnConstruct);
        try {
            // Under the test's @TempDir so JUnit cleans them up (not the global temp area).
            final Path srcRoot = Files.createTempDirectory(workDir, "src");
            final Path pkgDir = pkg.isEmpty() ? srcRoot : srcRoot.resolve(pkg.replace('.', '/'));
            Files.createDirectories(pkgDir);
            final Path srcFile = pkgDir.resolve(simple + ".java");
            Files.writeString(srcFile, source);

            final Path classesDir = Files.createTempDirectory(workDir, "classes");
            final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            final ByteArrayOutputStream errors = new ByteArrayOutputStream();
            final int rc = compiler.run(null, null, errors,
                    "-classpath", System.getProperty("java.class.path"),
                    "-d", classesDir.toString(), srcFile.toString());
            if (rc != 0) {
                throw new IllegalStateException(
                        "compiling " + className + " failed:\n" + errors.toString(StandardCharsets.UTF_8));
            }
            return classesDir;
        } catch (final IOException e) {
            throw new UncheckedIOException("compiling generated plugin " + className, e);
        }
    }

    private static String generateSource(final String pkg, final String simple, final String pluginId,
            final boolean implementsData, final boolean implementsActions, final String dataSpiVersion,
            final String actionSpiVersion, final String marker, final boolean throwOnConstruct) {
        final String pkgDecl = pkg.isEmpty() ? "" : "package " + pkg + ";\n";
        final String ctor = throwOnConstruct
                ? "  public " + simple + "() { throw new IllegalStateException(\"ctor boom\"); }\n"
                : "";
        final StringBuilder interfaces = new StringBuilder();
        if (implementsData) {
            interfaces.append("DataSourcePlugin");
        }
        if (implementsActions) {
            interfaces.append(interfaces.isEmpty() ? "" : ", ").append("ActionPlugin");
        }
        // A plugin implementing NEITHER still needs the lifecycle methods, so it implements the
        // supertype — which is itself a jar discovery must reject (no service file can name it).
        final String implemented = interfaces.isEmpty() ? "Plugin" : interfaces.toString();
        return pkgDecl
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import java.util.Set;\n"
                + "import com.soliscode.webui.datasource.spi.*;\n"
                + "public class " + simple + " implements " + implemented + " {\n"
                + ctor
                + "  public PluginDescriptor descriptor() {\n"
                + "    return new PluginDescriptor(\"" + pluginId + "\", Version.of(1,0,0), "
                + versionExpr(dataSpiVersion) + ", " + capabilitiesExpr(dataSpiVersion)
                + ", Set.of(), " + versionExpr(actionSpiVersion) + ");\n"
                + "  }\n"
                + "  public void init(PluginContext ctx) {}\n"
                + "  public void start() {}\n"
                + "  public void stop() {}\n"
                + "  public HealthStatus health() { return HealthStatus.up(); }\n"
                + "  public String marker() { return \"" + marker + "\"; }\n"
                + actionBody(implementsActions, marker)
                + "}\n";
    }

    private static String actionBody(final boolean implementsActions, final String marker) {
        if (!implementsActions) {
            return "";
        }
        // The marker comes back through params() so a routing test can prove WHICH instance answered,
        // not merely that something did.
        return "  public ActionPlugin.ActionParams params(ActionPlugin.ActionParamsRequest r) {\n"
                + "    return ActionPlugin.ActionParams.of("
                + "Map.of(\"marker\", \"" + marker + "\"), Map.of());\n"
                + "  }\n";
    }

    private static String versionExpr(final String version) {
        return version == null ? "null" : "Version.parse(\"" + version + "\")";
    }

    private static String capabilitiesExpr(final String dataSpiVersion) {
        return dataSpiVersion == null ? "Set.of()" : "Set.of(Capability.SUBSCRIBE)";
    }

    private static void writeCompiledClasses(final JarOutputStream out, final Path classesDir)
            throws IOException {
        try (Stream<Path> files = Files.walk(classesDir)) {
            final List<Path> classFiles =
                    files.filter(p -> p.toString().endsWith(".class")).sorted().toList();
            for (final Path classFile : classFiles) {
                final String entryName = classesDir.relativize(classFile).toString().replace('\\', '/');
                out.putNextEntry(new JarEntry(entryName));
                out.write(Files.readAllBytes(classFile));
                out.closeEntry();
            }
        }
    }

    private static void writeHostClassCopy(final JarOutputStream out, final String binaryName)
            throws IOException {
        final String resource = binaryName.replace('.', '/') + ".class";
        try (InputStream in = PluginJars.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("no class file on the test classpath for " + binaryName);
            }
            out.putNextEntry(new JarEntry(resource));
            out.write(in.readAllBytes());
            out.closeEntry();
        }
    }

    private static void writeServiceEntry(final JarOutputStream out, final String service,
            final String... classNames) throws IOException {
        out.putNextEntry(new JarEntry("META-INF/services/" + service));
        for (final String className : classNames) {
            if (className != null && !className.isBlank()) {
                out.write((className + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        out.closeEntry();
    }
}
