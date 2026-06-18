package com.soliscode.webui.datasource.spi.tck;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.QueryCursor;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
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

    /** Override to {@code true} when the plugin implements {@code snapshot()} (runs the snapshot suite). */
    protected boolean providesSnapshot() {
        return false;
    }

    /** A runnable query for the QUERY suite; return {@code null} (default) to skip it. */
    protected QuerySpec querySpec() {
        return null;
    }

    /** A runnable command for the COMMAND suite; return {@code null} (default) to skip it. */
    protected CommandRequest commandRequest() {
        return null;
    }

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

    // --- snapshot (SUBSCRIBE companion) ---------------------------------------------------------------

    @Test
    void snapshotRowsAreWellFormed() {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE) && providesSnapshot(), "no snapshot");
        plugin.init(context);
        plugin.start();
        final Set<RecordKey> keys = new HashSet<>();
        try (SnapshotResult snapshot = plugin.snapshot(table(), SnapshotRequest.of(10_000))) {
            final Iterator<Map.Entry<RecordKey, FieldMap>> rows = snapshot.rows();
            while (rows.hasNext()) {
                final Map.Entry<RecordKey, FieldMap> row = rows.next();
                assertNotNull(row.getKey(), "snapshot row key");
                assertNotNull(row.getValue(), "snapshot rows are full rows, never null");
                assertTrue(keys.add(row.getKey()), "at most one snapshot row per key: " + row.getKey());
            }
            snapshot.close();   // close is idempotent (try-with-resources closes again)
        }
    }

    @Test
    void snapshotReflectsRecordsAlreadyDelivered() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE) && providesSnapshot(), "no snapshot");
        plugin.init(context);
        plugin.start();
        final RecordingListener listener = new RecordingListener();
        final Subscription subscription = plugin.subscribe(table(), listener);
        final Set<RecordKey> deliveredLive;
        try {
            assertTrue(listener.awaitTotal(5, 5_000), "expected deliveries to establish read-your-own-emits");
            deliveredLive = new HashSet<>(listener.records());
            listener.deletes().forEach(deliveredLive::remove);
        } finally {
            subscription.close();
        }
        final Set<RecordKey> snapshotKeys = new HashSet<>();
        try (SnapshotResult snapshot = plugin.snapshot(table(), SnapshotRequest.of(10_000))) {
            snapshot.rows().forEachRemaining(row -> snapshotKeys.add(row.getKey()));
        }
        assertTrue(snapshotKeys.containsAll(deliveredLive),
                "snapshot must reflect every still-live record already delivered to the listener");
    }

    // --- QUERY ---------------------------------------------------------------------------------------

    @Test
    void queryPagesThenStaysExhausted() {
        final QuerySpec spec = querySpec();
        assumeTrue(plugin.descriptor().supports(Capability.QUERY) && spec != null, "no QUERY");
        plugin.init(context);
        plugin.start();
        try (QueryCursor cursor = plugin.query(spec)) {
            assertNotNull(cursor.schema(), "query cursor schema");
            int pages = 0;
            List<FieldMap> page = cursor.nextPage();
            while (!page.isEmpty()) {
                assertTrue(page.size() <= spec.pageSize(), "a page must not exceed the page size");
                pages++;
                assertTrue(pages < 10_000, "cursor did not terminate");
                page = cursor.nextPage();
            }
            assertTrue(cursor.nextPage().isEmpty(), "an exhausted cursor stays empty");
            cursor.close();   // idempotent with try-with-resources
        }
    }

    @Test
    void queryCancelEndsPaging() {
        final QuerySpec spec = querySpec();
        assumeTrue(plugin.descriptor().supports(Capability.QUERY) && spec != null, "no QUERY");
        plugin.init(context);
        plugin.start();
        try (QueryCursor cursor = plugin.query(spec)) {
            cursor.cancel();
            cursor.cancel();   // idempotent
            assertTrue(cursor.nextPage().isEmpty(), "a cancelled cursor yields no further rows");
        }
    }

    // --- COMMAND -------------------------------------------------------------------------------------

    @Test
    void executeMakesExactlyOneTerminalCall() throws InterruptedException {
        final CommandRequest command = commandRequest();
        assumeTrue(plugin.descriptor().supports(Capability.COMMAND) && command != null, "no COMMAND");
        plugin.init(context);
        plugin.start();
        final TckCommandCallback callback = new TckCommandCallback();
        plugin.execute(command, callback);
        assertTrue(callback.awaitTerminal(command.timeout().toMillis() + 5_000, TimeUnit.MILLISECONDS),
                "execute must reach a terminal (result|reject) within the deadline");
        assertEquals(1, callback.terminalCalls(), "exactly one terminal call");
        assertFalse(callback.sawViolation(), "no duplicate ack / multiple terminal calls");
    }
}
