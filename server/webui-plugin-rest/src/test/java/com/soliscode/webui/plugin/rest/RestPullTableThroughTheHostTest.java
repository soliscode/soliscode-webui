package com.soliscode.webui.plugin.rest;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.transport.spi.TableStatus;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A REST pull table driven by the REAL plugin host (#318, acceptance 1): a source whose table declares
 * a param the plugin never names is accepted (ANY_PARAM), read at its templated URL when a scope is
 * demanded, its rows keyed and stamped on the bus, and re-read on invalidation (the path a command's
 * {@code refreshes} takes, #316) and on its {@code refreshMs}.
 */
class RestPullTableThroughTheHostTest {

    private static final long AWAIT_NANOS = Duration.ofSeconds(10).toNanos();
    private static final String SOURCE = "sim";
    private static final String TABLE = "agents";
    private static final String PATH = "/api/runs/R1/agents";

    private static WireMockServer wireMock;
    private final InProcTransport transport = new InProcTransport();
    private final Map<String, FieldMap> rows = new ConcurrentHashMap<>();
    private DefaultPluginHost host;
    private DemandPublisher demand;
    private AutoCloseable subscription;

    @BeforeAll
    static void startWireMock() {
        wireMock = new WireMockServer(options().dynamicPort());
        wireMock.start();
    }

    @AfterAll
    static void stopWireMock() {
        wireMock.stop();
    }

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (demand != null) {
            demand.close();
        }
        if (subscription != null) {
            subscription.close();
        }
        if (host != null) {
            host.close();
        }
        transport.close();
    }

    private void start(final Duration refresh) {
        final TableSpec table = new TableSpec(TABLE, List.of("runId", "agentId"),
                TableSpec.of(TABLE, List.of("runId", "agentId")).schema(), Map.of(),
                List.of(TableSpec.Param.of("runId")), TableSpec.Feed.polled(refresh));
        host = DefaultPluginHost.create(transport, PluginRegistry.of(List.of(
                new DiscoveredPlugin(new RestPlugin().descriptor(), RestPlugin.class))));
        host.startSource(new SourceDefinition(SOURCE, "soliscode.rest", Map.of(
                "baseUrl", wireMock.baseUrl(),
                "table." + TABLE + ".url", "/api/runs/{runId}/agents"), List.of(table)));
        subscription = transport.subscribeRecords(TABLE, Map.of(), new RecordHandler() {
            @Override
            public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                    final RecordDelta delta) {
                if (delta instanceof final RecordDelta.Upsert upsert) {
                    rows.put(upsert.key().value(), upsert.fields());
                }
            }

            @Override
            public void onClear() {
                rows.clear();
            }

            @Override
            public void onGap(final int partition, final long fromSeq, final long toSeq) {
                // A gap is the consumer's re-snapshot cue; nothing for this test to do.
            }

            @Override
            public void onStatus(final TableStatus status) {
                // Not what this test observes.
            }
        });
        demand = transport.demandPublisher("ui-1");
        demand.demandScopes(Set.of(new TableScope(TABLE, FieldMap.builder().string("runId", "R1").build())));
    }

    private static boolean await(final BooleanSupplier condition) {
        final long deadline = System.nanoTime() + AWAIT_NANOS;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.onSpinWait();
        }
        return condition.getAsBoolean();
    }

    private static int reads() {
        return wireMock.findAll(getRequestedFor(urlEqualTo(PATH))).size();
    }

    @Test
    void aScopedPullTableIsReadAtItsTemplatedUrlAndReReadOnInvalidation() {
        wireMock.stubFor(get(urlEqualTo(PATH)).willReturn(okJson("[{\"agentId\":\"a\",\"fills\":1}]")));
        start(Duration.ZERO);

        assertTrue(await(() -> rows.containsKey("2:R11:a")), "the scope's rows never reached the bus: " + rows);
        assertEquals("R1", rows.get("2:R11:a").getString("runId"), "stamped from the path");

        // A command's `refreshes` (and ctx.invalidate) land here: the next read sees the new state.
        wireMock.stubFor(get(urlEqualTo(PATH)).willReturn(okJson(
                "[{\"agentId\":\"a\",\"fills\":2},{\"agentId\":\"b\",\"fills\":0}]")));
        assertEquals(1, host.invalidateTable(SOURCE, TABLE), "the one held scope was re-read");
        assertTrue(await(() -> rows.containsKey("2:R11:b")
                && Long.valueOf(2).equals(rows.get("2:R11:a").getLong("fills"))), "the re-read never landed: " + rows);
    }

    @Test
    void aPullTableIsReReadOnItsCadence() {
        wireMock.stubFor(get(urlEqualTo(PATH)).willReturn(okJson("[{\"agentId\":\"a\"}]")));
        start(Duration.ofMillis(200));
        assertTrue(await(() -> reads() >= 3), "re-read on refreshMs: " + reads() + " reads");
    }
}
