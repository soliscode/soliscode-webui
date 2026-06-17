package com.soliscode.webui.plugin.host.discovery;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;

/**
 * Child-first (parent-last) classloader for one plugin jar: the plugin's own classes win over the
 * host's, so two plugins can bundle different versions of the same library without colliding
 * (plugin-host.md §Discovery). The exceptions are <em>parent-pinned</em> package prefixes — the
 * data-source SPI and the shared record/field model ({@code webui-common}) — which must resolve to the
 * host's single copy so SPI types ({@code DataSourcePlugin}, {@code FieldMap}, …) are identical across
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
     * duplicated per plugin. The SPI and {@code webui-common} are the host/plugin contract surface; the
     * JDK prefixes can never be satisfied from a plugin jar anyway but are listed so they skip the
     * child-first probe.
     */
    private static final List<String> PARENT_PINNED = List.of(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.soliscode.webui.datasource.spi.",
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
