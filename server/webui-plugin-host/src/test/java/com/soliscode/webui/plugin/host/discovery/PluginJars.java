package com.soliscode.webui.plugin.host.discovery;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * {@link com.soliscode.webui.datasource.spi.DataSourcePlugin} compiled against the SPI on the test
 * classpath, a {@code SolisCode-SPI-Version} manifest header, and a {@code META-INF/services} provider
 * entry. A raw variant skips compilation to probe the manifest gate and malformed service declarations.
 */
final class PluginJars {

    static final String SPI_SERVICE = "com.soliscode.webui.datasource.spi.DataSourcePlugin";

    private PluginJars() {
    }

    /**
     * A compiled plugin jar. {@code className} is the fully-qualified generated class; reusing the same
     * {@code className} across two jars (different {@code pluginId}) is the isolation test. {@code marker}
     * is returned by a generated {@code marker()} method so behavioral divergence is observable.
     */
    static Path compiledPlugin(final Path dir, final String fileName, final String className,
            final String pluginId, final String spiVersion, final String marker) {
        return compiledPlugin(dir, fileName, className, pluginId, spiVersion, spiVersion, marker, false);
    }

    /**
     * Full control: a separate manifest vs descriptor SPI version (to probe the post-load descriptor
     * cross-check) and a constructor that throws (to probe instantiation failure at discovery).
     */
    static Path compiledPlugin(final Path dir, final String fileName, final String className,
            final String pluginId, final String manifestSpiVersion, final String descriptorSpiVersion,
            final String marker, final boolean throwOnConstruct) {
        final Path classesDir =
                compile(dir, className, pluginId, descriptorSpiVersion, marker, throwOnConstruct);
        final Manifest manifest = manifestWith(manifestSpiVersion);
        final Path jar = dir.resolve(fileName);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            writeCompiledClasses(out, classesDir);
            writeServiceEntry(out, className);
        } catch (final IOException e) {
            throw new UncheckedIOException("building plugin jar " + jar, e);
        }
        return jar;
    }

    /**
     * A jar with a manifest and a service entry but no compiled class — for asserting the manifest SPI
     * gate runs before any plugin class is touched, and that a service entry naming a missing class is
     * reported, not silently ignored. {@code serviceClassName} may be null/blank to omit the entry.
     */
    static Path rawJar(final Path dir, final String fileName, final String spiVersion,
            final String serviceClassName) {
        final Manifest manifest = manifestWith(spiVersion);
        final Path jar = dir.resolve(fileName);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            if (serviceClassName != null && !serviceClassName.isBlank()) {
                writeServiceEntry(out, serviceClassName);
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
            writeServiceEntry(out, serviceClassName);
        } catch (final IOException e) {
            throw new UncheckedIOException("building jar " + jar, e);
        }
        return jar;
    }

    private static Manifest manifestWith(final String spiVersion) {
        final Manifest manifest = new Manifest();
        final Attributes main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.put(new Attributes.Name(PluginDiscovery.SPI_VERSION_ATTRIBUTE), spiVersion);
        return manifest;
    }

    private static Path compile(final Path workDir, final String className, final String pluginId,
            final String descriptorSpiVersion, final String marker, final boolean throwOnConstruct) {
        final int lastDot = className.lastIndexOf('.');
        final String pkg = lastDot < 0 ? "" : className.substring(0, lastDot);
        final String simple = className.substring(lastDot + 1);
        final String source =
                generateSource(pkg, simple, pluginId, descriptorSpiVersion, marker, throwOnConstruct);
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
            final String spiVersion, final String marker, final boolean throwOnConstruct) {
        final String pkgDecl = pkg.isEmpty() ? "" : "package " + pkg + ";\n";
        final String ctor = throwOnConstruct
                ? "  public " + simple + "() { throw new IllegalStateException(\"ctor boom\"); }\n"
                : "";
        return pkgDecl
                + "import java.util.Set;\n"
                + "import com.soliscode.webui.datasource.spi.*;\n"
                + "public class " + simple + " implements DataSourcePlugin {\n"
                + ctor
                + "  public PluginDescriptor descriptor() {\n"
                + "    return new PluginDescriptor(\"" + pluginId + "\", Version.of(1,0,0),"
                + " Version.parse(\"" + spiVersion + "\"), Set.of(Capability.SUBSCRIBE));\n"
                + "  }\n"
                + "  public void init(PluginContext ctx) {}\n"
                + "  public void start() {}\n"
                + "  public void stop() {}\n"
                + "  public HealthStatus health() { return HealthStatus.up(); }\n"
                + "  public String marker() { return \"" + marker + "\"; }\n"
                + "}\n";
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

    private static void writeServiceEntry(final JarOutputStream out, final String className)
            throws IOException {
        out.putNextEntry(new JarEntry("META-INF/services/" + SPI_SERVICE));
        out.write((className + "\n").getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }
}
