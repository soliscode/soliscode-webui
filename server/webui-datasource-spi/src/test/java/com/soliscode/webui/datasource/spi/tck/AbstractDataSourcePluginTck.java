package com.soliscode.webui.datasource.spi.tck;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Reusable conformance suite every plugin module runs (ADR-0009, plugin-spi.md §TCK). A plugin
 * module subclasses this and supplies a fresh plugin, its config, and a table to subscribe to;
 * the suite drives lifecycle, descriptor, capability behavior, and host error-containment against
 * the reference {@link VirtualThreadScheduler}/{@link SimplePluginContext} (identical semantics to
 * the monolith wiring).
 */
public abstract class AbstractDataSourcePluginTck {

    private DataSourcePlugin plugin;
    private VirtualThreadScheduler scheduler;
    private PluginContext context;

    /** A fresh, un-initialized plugin instance. */
    protected abstract DataSourcePlugin createPlugin();

    /** Config for the source instance under test. */
    protected abstract Map<String, String> config();

    /** A table the plugin can serve (used only when SUBSCRIBE is declared). */
    protected abstract TableSpec table();

    @BeforeEach
    void initPlugin() {
        plugin = createPlugin();
        scheduler = new VirtualThreadScheduler();
        context = new SimplePluginContext("tck-source", config(), scheduler);
    }

    @AfterEach
    void stopPlugin() {
        try {
            plugin.stop();
        } finally {
            scheduler.close();
        }
    }

    @Test
    void descriptorIsWellFormed() {
        final PluginDescriptor descriptor = plugin.descriptor();
        assertNotNull(descriptor, "descriptor()");
        assertFalse(descriptor.pluginId().isBlank(), "pluginId must not be blank");
        assertFalse(descriptor.capabilities().isEmpty(), "capabilities must be non-empty");
        assertNotNull(descriptor.pluginVersion(), "pluginVersion");
        assertNotNull(descriptor.spiVersion(), "spiVersion");
    }

    @Test
    void lifecycleInitStartStopWithIdempotentStop() {
        plugin.init(context);
        plugin.start();
        assertEquals(HealthStatus.State.UP, plugin.health().state(), "running plugin should be UP");
        plugin.stop();
        // stop is idempotent — a second call must not throw.
        plugin.stop();
    }

    @Test
    void subscribeDeliversRecordsThenStopsOnClose() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final RecordingListener listener = new RecordingListener();
        final Subscription subscription = plugin.subscribe(table(), listener);
        try {
            assertTrue(listener.awaitTotal(5, 5_000),
                    "expected at least 5 deliveries within 5s, got " + listener.totalDeliveries());
        } finally {
            subscription.close();
        }
        // After close, waiting for further deliveries should time out (stream stopped).
        final int afterClose = listener.totalDeliveries();
        final boolean grew = listener.awaitTotal(afterClose + 2, 300);
        assertFalse(grew, "deliveries should cease promptly after close");
    }

    @Test
    void listenerExceptionDoesNotBreakTheStream() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final RecordingListener listener = new RecordingListener(true);
        final Subscription subscription = plugin.subscribe(table(), listener);
        try {
            // The first delivery throws; the host contains it and later deliveries still arrive.
            assertTrue(listener.awaitTotal(3, 5_000),
                    "stream should continue after a listener exception");
        } finally {
            subscription.close();
        }
    }

    @Test
    void stopCancelsActiveSubscriptionsAndIsIdempotent() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final RecordingListener listener = new RecordingListener();
        plugin.subscribe(table(), listener);
        assertTrue(listener.awaitTotal(3, 5_000), "expected deliveries before stop");
        plugin.stop();
        final int afterStop = listener.totalDeliveries();
        assertFalse(listener.awaitTotal(afterStop + 3, 300),
                "stop must cancel active subscriptions (no further deliveries)");
        plugin.stop();
    }

    @Test
    void subscriptionCloseIsIdempotent() {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final Subscription subscription = plugin.subscribe(table(), new RecordingListener());
        subscription.close();
        // A second close must not throw.
        subscription.close();
    }

    @Test
    void perKeyDeliveryIsNotConcurrent() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final ConcurrencyDetectingListener listener = new ConcurrencyDetectingListener();
        final Subscription subscription = plugin.subscribe(table(), listener);
        try {
            assertTrue(listener.awaitTotal(20, 5_000), "expected a run of deliveries");
            assertFalse(listener.sawConcurrentSameKey(),
                    "callbacks for the same key must not run concurrently");
        } finally {
            subscription.close();
        }
    }
}
