/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.call;

import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.datasource.spi.Plugin;

/**
 * Runs a plugin call with the plugin's own class loader as the thread's CONTEXT class loader (#221).
 *
 * <p>An isolated plugin's classes live in a child-first loader built from its jar; the host threads that
 * call into it carry the host's loader. A library that resolves a class <em>by name</em> — through
 * {@code ServiceLoader}, a class-typed config default, {@code DriverManager} — asks the context loader
 * and gets the host's, which cannot see anything inside the plugin jar. kafka-clients does exactly this
 * while initialising {@code ConsumerConfig}, so every subscribe on the monolith died with
 * {@code ExceptionInInitializerError} before this existed. The host owns the threads, so the host owes
 * the guarantee; the alternative is every plugin author rediscovering it, which is how the SQL plugin
 * came to need an explicit {@code Class.forName} for its own bundled driver.
 *
 * <p><strong>Why the host wraps CALLS and not the instance.</strong> Wrapping the instance — a proxy
 * from {@code DiscoveredPlugin.newInstance()} — would have covered every crossing from one place,
 * including the one outside this module, and was the first design (ADR-0038 §4). It is wrong here: the
 * host asks <em>"does this plugin override that SPI default?"</em> in four places —
 * {@code refuseUnwidenedPlugin}, {@code overridesScopeReleased} and {@code overridesRefuseScope} here,
 * plus the TCK's own probe — and a wrapper declares every interface method concretely, so
 * {@code isDefault()} is always false and a wrapped instance answers "overrides everything". The three
 * production sites read {@code discovered.pluginClass()} and so would have survived, but a one-line
 * refactor to the instance would invert them silently. {@code DiscoveredPluginTest} also pins that
 * {@code asDataSource()} returns the concrete object, and {@code activePlugin()} is a public accessor
 * whose result is legitimately cast to a concrete plugin type.
 *
 * <p>The cost of this choice is an enumeration nothing enforces, so the enumeration is tested rather
 * than trusted: {@code PluginContextLoaderTest} redefines a plugin that reports its own context loader
 * from every SPI method into a loader of its own, drives it through the real host, and fails for any
 * crossing that forgot. It found CONSTRUCTION that way, which the first enumeration had missed.
 *
 * <p><strong>Scheduled work needs no call here.</strong> A virtual thread inherits its submitter's
 * context loader, so work a plugin hands to {@code ctx.scheduler().execute(...)} from inside a wrapped
 * call already runs under the plugin's loader. A pooled timer thread does not — it keeps whatever the
 * thread that grew the pool had — which {@code VirtualThreadScheduler} handles at its own seam.
 *
 * <p>Nothing here catches: the body's exceptions propagate exactly as they did, because the host's
 * containment (and {@code SourceSupervisor}'s restart accounting) is built on the exact throwable.
 */
public final class PluginCall {

    private PluginCall() {
    }

    /**
     * Run {@code body} under {@code plugin}'s loader.
     *
     * @param plugin the plugin whose class's loader is installed for the call
     * @param body   the plugin code to run; what it throws propagates unchanged
     */
    public static void run(final Plugin plugin, final Runnable body) {
        call(plugin, () -> {
            body.run();
            return null;
        });
    }

    /**
     * Call {@code body} under {@code plugin}'s loader and return its value.
     *
     * <p>Wrap the whole region in which plugin code runs, not just the SPI call: a {@code SnapshotResult}
     * is the plugin's object, so iterating its rows and closing it is plugin code too, and the loader has
     * to still be installed when that happens.
     *
     * @param <T>    the body's result type
     * @param plugin the plugin whose class's loader is installed for the call
     * @param body   the plugin code to run; what it throws propagates unchanged
     * @return what {@code body} returned
     */
    public static <T> T call(final Plugin plugin, final Supplier<T> body) {
        try (Scope scope = scope(plugin.getClass().getClassLoader())) {
            return body.get();
        }
    }

    /**
     * Back to the HOST's loader, for the inbound edge: host code a plugin calls.
     *
     * <p>Without this the fix leaks the other way. A plugin's poll thread carries the plugin's loader
     * (it inherited it from the wrapped {@code subscribe} that submitted it), so after this change
     * {@code SubscriptionListener.onRecord} — and the whole ingest path behind it — would run under the
     * plugin's loader, where today it runs under the host's. And {@code ctx.invalidate} reaches
     * {@code SourceRuntime}'s {@code scheduler.schedule(this::trailingRead, …)}: a HOST task submitted
     * from a plugin thread, which would then inherit the plugin's loader for host read and publish work.
     * The design gate found that path and it is why "a task runs under its submitter's loader" is only
     * true once both edges are closed.
     *
     * <p>So the rule is symmetric, and the change is additive rather than ambient: plugin code gets the
     * plugin's loader, host code keeps the one it has today.
     *
     * <p>The host's loader is this class's own — the one that loaded the plugin host, which is what any
     * host-side by-name lookup wants.
     *
     * @return a scope whose {@code close()} restores the caller's loader; use it in try-with-resources
     */
    public static Scope hostScope() {
        return scope(PluginCall.class.getClassLoader());
    }

    /**
     * The loader installed for a block, for the crossings a {@code Supplier} cannot express: a body that
     * throws checked exceptions, or one that has no instance to ask yet.
     *
     * <p>CONSTRUCTION is the second kind. {@code DiscoveredPlugin.construct} runs the plugin's own
     * constructor, which is plugin code like any other — one that builds an {@code ObjectMapper} or an
     * admin client out of its bundled jar fails exactly the way {@code subscribe} did. That crossing was
     * missing from the enumeration this fix was written from, and {@code PluginContextLoaderTest} found
     * it on its first run, which is the whole argument for that test existing.
     *
     * @param pluginLoader the loader to install, or null for a class the bootstrap loader defined
     *                     ({@code Class.getClassLoader()}'s null), which installs nothing
     * @return a scope whose {@code close()} restores the caller's loader (a no-op when nothing was swapped);
     *         use it in try-with-resources
     */
    public static Scope scope(final @Nullable ClassLoader pluginLoader) {
        final Thread current = Thread.currentThread();
        final ClassLoader caller = current.getContextClassLoader();
        // A bundled plugin's loader IS the host's, which is the common case and every unit test: skip the
        // swap entirely rather than write the same loader back and forth. A null pluginLoader would mean
        // a bootstrap class, which no plugin can be.
        // Identity, not equals: the swap is skipped only when the very loader is already installed.
        @SuppressWarnings("ReferenceEquality")
        final boolean alreadyInstalled = pluginLoader == caller;
        if (pluginLoader == null || alreadyInstalled) {
            return new Scope(false, null);
        }
        current.setContextClassLoader(pluginLoader);
        return new Scope(true, caller);
    }

    /**
     * Restores the caller's loader. Not {@code Closeable}: closing it throws nothing.
     *
     * <p>The flag is separate from the value because {@code null} is a legal context loader — a thread
     * whose loader is the bootstrap one — and a null-as-sentinel conflated "nothing to restore" with
     * "restore null", leaving the plugin's loader installed on exactly that thread for good. Found by
     * the Codex MR review; one field, and the kind of defect that never reproduces in a test written
     * from the happy path.
     */
    public static final class Scope implements AutoCloseable {

        private final boolean swapped;
        private final @Nullable ClassLoader restore;

        private Scope(final boolean didSwap, final @Nullable ClassLoader toRestore) {
            this.swapped = didSwap;
            this.restore = toRestore;
        }

        @Override
        public void close() {
            if (swapped) {
                Thread.currentThread().setContextClassLoader(restore);
            }
        }
    }
}
