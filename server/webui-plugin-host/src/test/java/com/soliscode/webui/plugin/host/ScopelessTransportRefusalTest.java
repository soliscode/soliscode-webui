/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.CommandClient;
import com.soliscode.webui.transport.spi.CommandHandler;
import com.soliscode.webui.transport.spi.CommandServer;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.DemandView;
import com.soliscode.webui.transport.spi.LeaseManager;
import com.soliscode.webui.transport.spi.NotificationHandler;
import com.soliscode.webui.transport.spi.NotificationPublisher;
import com.soliscode.webui.transport.spi.NotificationSubscription;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.RecordSubscription;
import com.soliscode.webui.transport.spi.SnapshotProvider;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.SnapshotServer;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A source whose table declares params will not start on a transport that cannot carry a scope.
 *
 * <p><strong>The configuration this guards does not exist yet.</strong> A parameterised table can only
 * be declared in metadata, which only the monolith reads, and the monolith hardcodes the in-process
 * transport; the adapter, the one process that runs Kafka, has no syntax for params at all. So this is
 * reached here through the host's own API and by nothing in production — which is exactly why it is
 * pinned: the failure it replaces is silent (params dropped by the SPI default, the unscoped demand
 * then refused by the runtime, a panel that never fills, a WARNING nobody reads), and it becomes
 * reachable the moment the UI-server transport is made selectable.
 *
 * <p>The fixture is a DELEGATE over the real {@link InProcTransport} that differs in exactly one
 * respect — its {@link DemandView} inherits the lossy default rather than overriding it. That is the
 * difference the host looks for, and no descriptor reports it. Every method where {@link InProcTransport}
 * differs from the SPI default forwards — four of those defaults throw and one drops a lease epoch, so a
 * fixture that inherited them would differ in ways this sentence denies. The two it does NOT forward are
 * the ones the real transport inherits too, which is what makes "exactly one respect" literal.
 */
final class ScopelessTransportRefusalTest {

    private static final String TABLE = "files";
    private static final String SOURCE = "fs";

    private final InProcTransport real = new InProcTransport();
    private DefaultPluginHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
        real.close();
    }

    /** Everything the real transport does, except that its demand view cannot carry a scope. */
    private final class ScopelessTransport implements Transport {

        @Override
        public RecordPublisher recordPublisher(final String tableId) {
            return real.recordPublisher(tableId);
        }

        @Override
        public RecordSubscription subscribeRecords(final String tableId,
                final Map<Integer, Long> fromWatermark, final RecordHandler handler) {
            return real.subscribeRecords(tableId, fromWatermark, handler);
        }

        @Override
        public SnapshotServer snapshotServer(final String tableId, final SnapshotProvider provider) {
            return real.snapshotServer(tableId, provider);
        }

        @Override
        public CompletionStage<SnapshotResponse> requestSnapshot(final String tableId,
                final String uiServerId, final SnapshotRequest request) {
            return real.requestSnapshot(tableId, uiServerId, request);
        }

        @Override
        public DemandPublisher demandPublisher(final String uiServerId) {
            return real.demandPublisher(uiServerId);
        }

        @Override
        public DemandView demandView() {
            // The whole fixture: `demandedScopes()` is NOT overridden, so the SPI default fabricates
            // unscoped scopes — which is what KafkaTransport does today by omission.
            final DemandView delegate = real.demandView();
            return delegate::demandedTables;
        }

        // The DEFAULTED methods, delegated too. Not tidiness: four of the Transport defaults throw
        // UnsupportedOperationException, and `snapshotServer(String, long, SnapshotProvider)` silently
        // drops the lease epoch — which `SourceRuntime` calls on the path one of these tests starts a
        // source through. A fixture whose fidelity is its reason to be trusted has to be faithful; an
        // earlier version claimed "differs in exactly one respect" while differing in eight.

        @Override
        public SnapshotServer snapshotServer(final String tableId, final long leaseEpoch,
                final SnapshotProvider provider) {
            return real.snapshotServer(tableId, leaseEpoch, provider);
        }

        @Override
        public NotificationPublisher notificationPublisher(final String adapterGroup) {
            return real.notificationPublisher(adapterGroup);
        }

        @Override
        public NotificationSubscription subscribeNotifications(final String uiServerId,
                final String adapterGroup, final NotificationHandler handler) {
            return real.subscribeNotifications(uiServerId, adapterGroup, handler);
        }

        @Override
        public CommandClient commandClient() {
            return real.commandClient();
        }

        @Override
        public CommandServer commandServer(final String adapterGroup, final CommandHandler handler) {
            return real.commandServer(adapterGroup, handler);
        }

        @Override
        public LeaseManager leaseManager() {
            return real.leaseManager();
        }

        @Override
        public boolean isConnected() {
            return real.isConnected();
        }

        @Override
        public void close() {
            // The real transport is closed by the test.
        }
    }

    private DefaultPluginHost hostOver(final Transport transport) {
        final PluginDescriptor descriptor = new PluginDescriptor(RefusingTestPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 5, 0), Set.of(Capability.SNAPSHOT), Set.of(), null,
                Set.of("dir"), Set.of());
        return new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, RefusingTestPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(),
                Duration.ofMillis(20));
    }

    private static SourceDefinition scopedSource() {
        return new SourceDefinition(SOURCE, RefusingTestPlugin.PLUGIN_ID, Map.of(),
                List.of(new TableSpec(TABLE, List.of("dir"),
                        TableSpec.of(TABLE, List.of("dir")).schema(), Map.of(),
                        List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(Duration.ZERO))));
    }

    private static SourceDefinition plainSource() {
        return new SourceDefinition(SOURCE, RefusingTestPlugin.PLUGIN_ID, Map.of(),
                List.of(TableSpec.of(TABLE, List.of("dir"))));
    }

    @Test
    void aParameterisedTableWillNotStartOnATransportThatCannotCarryAScope() {
        host = hostOver(new ScopelessTransport());

        final IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> host.startSource(scopedSource()));

        assertTrue(refused.getMessage().contains(TABLE), refused.getMessage());
        assertTrue(refused.getMessage().contains("does not carry scopes"), refused.getMessage());
    }

    /**
     * The ACCEPT direction, and it is what keeps the guard from being a check that always fires: the
     * same source, the same plugin, the same table, on the real in-process transport.
     */
    @Test
    void theSameSourceStartsOnATransportThatDoesCarryScopes() {
        host = hostOver(real);

        assertDoesNotThrow(() -> host.startSource(scopedSource()));
    }

    /**
     * An UNPARAMETERISED source is unaffected on the same scopeless transport.
     *
     * <p>What this pins is the params gate: drop {@code scoped.isEmpty() ||} from the guard and it
     * fails. It does NOT pin "the view is never asked for" — an earlier javadoc here claimed that, and
     * the host asks for the view anyway via {@code ensureDemandRouter} on the first source it starts,
     * whatever that source declares.
     */
    @Test
    void anUnparameterisedSourceIsUnaffectedOnAScopelessTransport() {
        host = hostOver(new ScopelessTransport());

        assertDoesNotThrow(() -> host.startSource(plainSource()));
    }
}
