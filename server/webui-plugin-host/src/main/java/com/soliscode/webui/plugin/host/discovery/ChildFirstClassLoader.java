package com.soliscode.webui.plugin.host.discovery;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Enumeration;
import java.util.List;

/**
 * Child-first (parent-last) classloader for one plugin jar: the plugin's own classes win over the
 * host's, so two plugins can bundle different versions of the same library without colliding
 * (plugin-host.md §Discovery). The exceptions are <em>parent-pinned</em> package prefixes — the
 * two plugin SPIs and the shared record/field model ({@code webui-common}) — which must resolve to the
 * host's single copy so SPI types ({@code DataSourcePlugin}, {@code ActionPlugin}, {@code FieldMap}, …)
 * are identical across
 * the host/plugin boundary; otherwise {@link java.util.ServiceLoader} and every cast across that
 * boundary would fail with the "same name, different classloader" mismatch. JDK packages are always
 * parent-loaded.
 *
 * <p><strong>SLF4J is shared when the host has it (#263).</strong> A plugin that bundles {@code slf4j-api}
 * (Kafka for kafka-clients, the system plugin for OSHI) would otherwise load its OWN
 * {@code LoggerFactory}, whose provider lookup sees only this jar's {@code META-INF/services/} (below)
 * and finds none — so the library logged to SLF4J's no-op logger, silently, whenever the plugin was
 * loaded from {@code webui.plugins.dir}. The decision is taken ONCE per loader, for the whole
 * {@code org.slf4j.} package: if the host can see {@code org.slf4j.LoggerFactory}, every {@code org.slf4j.}
 * class comes from the host, whose provider is then used; if it cannot, every one comes from the plugin,
 * which logs nowhere, as before, rather than failing. Never per class: an {@code org.slf4j} split across
 * two loaders is a {@link LinkageError} waiting for the first call that crosses it. This is not a pin
 * like the SPI prefixes — a host built on this module alone has no SLF4J, and a hard pin would turn a
 * plugin's silent logging there into a {@link NoClassDefFoundError}.
 *
 * <p>This is fault containment, not a security sandbox: plugins are operator-installed, trusted
 * artifacts (plugin-spi.md).
 */
final class ChildFirstClassLoader extends URLClassLoader {

    /**
     * Package prefixes always resolved from the parent, so these types stay shared rather than
     * duplicated per plugin. BOTH SPI packages are listed: {@code plugin.spi} (ADR-0029 §8) carries
     * {@code Plugin} and {@code ActionPlugin}, and an unpinned copy of either would make
     * {@code instanceof ActionPlugin} false for a plugin that plainly is one. {@code webui-common} is
     * the shared record/field model. Together they are the host/plugin contract surface; the
     * JDK prefixes can never be satisfied from a plugin jar anyway but are listed so they skip the
     * child-first probe.
     */
    private static final List<String> PARENT_PINNED = List.of(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.soliscode.webui.datasource.spi.",
            "com.soliscode.webui.plugin.spi.",
            "com.soliscode.webui.common.");

    /** The SLF4J API package, shared with the host when the host has it (#263). */
    private static final String SLF4J = "org.slf4j.";

    static {
        registerAsParallelCapable();
    }

    /** Whether {@link #SLF4J} resolves from the host; fixed at construction (class doc). */
    private final boolean hostHasSlf4j;

    ChildFirstClassLoader(final URL[] jarUrls, final ClassLoader hostParent) {
        super(jarUrls, hostParent);
        this.hostHasSlf4j = hostParent != null && hostParent.getResource("org/slf4j/LoggerFactory.class") != null;
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                if (hostHasSlf4j && name.startsWith(SLF4J)) {
                    // STRICTLY the host's: plain delegation would fall back to this jar for a class the
                    // host's SLF4J lacks, splitting the package across two loaders (class doc).
                    loaded = getParent().loadClass(name);
                } else {
                    loaded = isParentPinned(name) ? loadFromParent(name) : loadChildFirst(name);
                }
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }

    /**
     * Resolve {@code META-INF/services/} provider files from this jar only, so an isolated plugin's
     * {@link java.util.ServiceLoader} providers come solely from itself — the host classpath cannot leak
     * a {@code DataSourcePlugin} provider into a plugin's discovery (nor can a broken host provider fail
     * it). A shaded plugin bundles the services it needs, consistent with the child-first class policy.
     * All other resources keep the default (parent-first) lookup.
     */
    @Override
    public Enumeration<URL> getResources(final String name) throws IOException {
        if (name.startsWith("META-INF/services/")) {
            return findResources(name);
        }
        return super.getResources(name);
    }

    /** Try this jar's URLs first; fall back to the host for anything the plugin doesn't bundle. */
    private Class<?> loadChildFirst(final String name) throws ClassNotFoundException {
        try {
            return findClass(name);
        } catch (final ClassNotFoundException notInPlugin) {
            return loadFromParent(name);
        }
    }

    /** Standard parent-first delegation, so a pinned type resolves to the host's copy. */
    private Class<?> loadFromParent(final String name) throws ClassNotFoundException {
        return super.loadClass(name, false);
    }

    private static boolean isParentPinned(final String name) {
        for (final String prefix : PARENT_PINNED) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
