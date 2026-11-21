/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins the ADR-0024 lazy-native invariant: constructing {@link SystemInfoPlugin} and reading its
 * descriptor must load NO OSHI/JNA class — the monolith's preloaded registry does exactly that under
 * every profile, including {@code dev}/{@code demo} where no OSHI code may execute. The plugin (and
 * everything in its package) is loaded through a child-first classloader that refuses {@code oshi.*}
 * and {@code com.sun.jna.*} outright, so a violation fails with a {@code NoClassDefFoundError}
 * naming the offending type instead of passing silently.
 */
class NoOshiAtBootTest {

    private static final String PLUGIN_CLASS = "com.soliscode.webui.datasource.system.SystemInfoPlugin";

    @Test
    void constructingThePluginAndReadingTheDescriptorLoadsNoNativeCode() throws Exception {
        try (OshiBlockingClassLoader loader = new OshiBlockingClassLoader()) {
            final Class<?> pluginClass = Class.forName(PLUGIN_CLASS, true, loader);
            assertEquals(loader, pluginClass.getClassLoader(), "the plugin must load in the blocking loader");
            final Object plugin = pluginClass.getDeclaredConstructor().newInstance();
            final Method descriptor = pluginClass.getMethod("descriptor");
            final Object result = descriptor.invoke(plugin);
            final Object pluginId = result.getClass().getMethod("pluginId").invoke(result);
            assertEquals("soliscode.system", pluginId);
        }
    }

    /**
     * Child-first for this module's package (so the plugin's own references resolve here), delegating
     * everything else to the parent — except OSHI/JNA, which are refused unconditionally.
     */
    private static final class OshiBlockingClassLoader extends ClassLoader implements AutoCloseable {

        OshiBlockingClassLoader() {
            super(NoOshiAtBootTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("oshi.") || name.startsWith("com.sun.jna.")) {
                throw new ClassNotFoundException(
                        "native-code class must not load at plugin construction (ADR-0024): " + name);
            }
            if (name.startsWith("com.soliscode.webui.datasource.system.")) {
                synchronized (getClassLoadingLock(name)) {
                    final Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : defineFromClasspath(name);
                }
            }
            return super.loadClass(name, resolve);
        }

        private Class<?> defineFromClasspath(final String name) throws ClassNotFoundException {
            final String resource = name.replace('.', '/') + ".class";
            try (InputStream in = getParent().getResourceAsStream(resource)) {
                if (in == null) {
                    throw new ClassNotFoundException(name);
                }
                final byte[] bytes = in.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (final IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }

        @Override
        public void close() {
            // Nothing to release; AutoCloseable only so the test reads as scoped.
        }
    }
}
