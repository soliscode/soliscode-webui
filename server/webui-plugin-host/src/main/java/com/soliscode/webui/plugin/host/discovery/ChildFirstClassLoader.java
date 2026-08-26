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

    static {
        registerAsParallelCapable();
    }

    ChildFirstClassLoader(final URL[] jarUrls, final ClassLoader hostParent) {
        super(jarUrls, hostParent);
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                loaded = isParentPinned(name) ? loadFromParent(name) : loadChildFirst(name);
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
