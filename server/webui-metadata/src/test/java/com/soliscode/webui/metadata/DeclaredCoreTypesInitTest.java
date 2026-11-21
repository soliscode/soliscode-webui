/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-0052 D3's initialisation-order constraint, enforced. This JVM has long since initialised every class,
 * so the test loads them afresh in an isolated class loader (no parent but the platform's), where static
 * initialisers run again in the order a boot could take: {@code ViewTypeCatalog} first, then
 * {@code PackDeclaration}, then a declared core type is read. A constructor or static initialiser that
 * parsed the declared core types would run the {@code PackDeclaration} parser with its constant sets
 * unassigned, and loading would fail with {@code ExceptionInInitializerError}.
 */
class DeclaredCoreTypesInitTest {

    @Test
    void loadingTheCatalogFirstInAFreshClassLoaderWorks() throws Exception {
        final List<URL> urls = new ArrayList<>();
        for (final String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            urls.add(url(entry));
        }
        try (URLClassLoader fresh = new URLClassLoader(urls.toArray(URL[]::new),
                ClassLoader.getPlatformClassLoader())) {
            final Class<?> catalogClass = Class.forName(ViewTypeCatalog.class.getName(), true, fresh);
            assertTrue(catalogClass != ViewTypeCatalog.class, "the class must be a fresh copy");
            final Object core = catalogClass.getField("CORE").get(null);
            final Field reserved = Class.forName(PackDeclaration.class.getName(), true, fresh)
                    .getDeclaredField("RESERVED_IDS");
            reserved.setAccessible(true);
            assertTrue(((Set<?>) reserved.get(null)).contains("kpi"));
            final Method declaredType = catalogClass.getMethod("declaredType", String.class);
            final Object kpi = declaredType.invoke(core, "kpi");
            assertEquals("kpi", kpi.getClass().getMethod("name").invoke(kpi));
        }
    }

    private static URL url(final String entry) throws MalformedURLException {
        return new File(entry).toURI().toURL();
    }
}
