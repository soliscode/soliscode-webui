/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;

/**
 * Child-first (parent-last) classloader for one plugin jar: the plugin's own classes win over the
 * host's, so two plugins can bundle different versions of the same library without colliding
 * (plugin-host.md §Discovery). The exceptions are <em>parent-pinned</em> package prefixes — the
 * plugin SPI and the shared record/field model ({@code webui-common}) — which must resolve to the
 * host's single copy so SPI types ({@code DataSourcePlugin}, {@code ActionPlugin}, {@code FieldMap}, …)
 * are identical across the host/plugin boundary; otherwise {@link java.util.ServiceLoader} and every cast across that
 * boundary would fail with the "same name, different classloader" mismatch. JDK packages are always
 * parent-loaded.
 *
 * <p><strong>SLF4J is shared when the host has it (#263).</strong> A plugin that bundles {@code slf4j-api}
 * (Kafka for kafka-clients, the system plugin for OSHI) would otherwise load its OWN
 * {@code LoggerFactory}, whose provider lookup sees only this jar's {@code META-INF/services/} (below)
 * and finds none — so the library logged to SLF4J's no-op logger, silently, whenever the plugin was
 * loaded from {@code webui.plugins.dir}. The decision is taken ONCE per loader, for the slf4j-api
 * packages together ({@link #SLF4J_API}): if the host can load {@code org.slf4j.LoggerFactory}, every class
 * in them comes from the host, whose provider is then used; if it cannot, every one comes from the plugin,
 * which logs nowhere, as before, rather than failing. Never per class: an API split across two loaders is
 * a {@link LinkageError} waiting for the first call that crosses it. Only those four packages — Java
 * packages are not hierarchical, and {@code org.slf4j.bridge}, {@code org.slf4j.simple} and the like are
 * other artifacts a plugin may bundle and the host may lack. Sharing the API shares {@code MDC} too: a
 * value one side puts on a thread appears in the other's log lines. This is not a pin
 * like the SPI prefixes — a host built on this module alone has no SLF4J, and a hard pin would turn a
 * plugin's silent logging there into a {@link NoClassDefFoundError}.
 *
 * <p>This is fault containment, not a security sandbox: plugins are operator-installed, trusted
 * artifacts (plugin-spi.md).
 */
final class ChildFirstClassLoader extends URLClassLoader {

    /**
     * Package prefixes always resolved from the parent, so these types stay shared rather than
     * duplicated per plugin. {@code datasource.spi} carries both SPIs, {@code Plugin} and
     * {@code ActionPlugin} among them (ADR-0029's #355 amendment), and an unpinned copy of either would
     * make {@code instanceof ActionPlugin} false for a plugin that plainly is one. {@code webui-common} is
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
            "com.soliscode.webui.common.");

    /** The packages slf4j-api defines, shared with the host when the host has it (#263). */
    private static final Set<String> SLF4J_API =
            Set.of("org.slf4j", "org.slf4j.event", "org.slf4j.helpers", "org.slf4j.spi");

    static {
        registerAsParallelCapable();
    }

    /** Whether {@link #SLF4J_API} resolves from the host; fixed at construction (class doc). */
    private final boolean hostHasSlf4j;

    ChildFirstClassLoader(final URL[] jarUrls, final ClassLoader hostParent) {
        super(jarUrls, hostParent);
        this.hostHasSlf4j = canLoadSlf4j(hostParent);
    }

    /**
     * Probed by LOADING, the operation the strict path then relies on — not by finding the resource,
     * which a filtering parent can serve while refusing the class. Not initialised here.
     */
    private static boolean canLoadSlf4j(final ClassLoader hostParent) {
        if (hostParent == null) {
            return false;
        }
        try {
            Class.forName("org.slf4j.LoggerFactory", false, hostParent);
            return true;
        } catch (final ClassNotFoundException | LinkageError absent) {
            return false;
        }
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                if (hostHasSlf4j && isSlf4jApi(name)) {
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

    private static boolean isSlf4jApi(final String name) {
        final int dot = name.lastIndexOf('.');
        return dot > 0 && SLF4J_API.contains(name.substring(0, dot));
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
