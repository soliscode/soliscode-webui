/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.SnapshotServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-process snapshot routing (issue #44 slice 3): a provider registered on one transport serves a
 * requester on a <em>separate</em> transport over the {@code swp.snap.req/resp} topics — the case the
 * single-instance contract test cannot cover. Proves rows + watermark round-trip, epoch fencing rejects a
 * superseded holder, and a multi-chunk snapshot reassembles in order. Both transports share a namespace
 * (so their topics match) but have distinct reply identities.
 */
@Tag("integration")
class KafkaSnapshotRoutingTest {

    private static final String TABLE = "table.routed";
    private static final String GROUP = "grp";

    private static KafkaTransport newTransport(final String namespace, final String serverId,
            final Duration snapshotTimeout) {
        return new KafkaTransport(KafkaTestBroker.bootstrapServers(), namespace, Duration.ofSeconds(15),
                serverId, snapshotTimeout);
    }

    private static String namespace() {
        return "ns" + UUID.randomUUID().toString().replace("-", "");
    }

    private static TableRecord row(final String key, final long ordinal) {
        return new TableRecord(TABLE, RecordKey.of(key), 0L, 0L,
                FieldMap.builder().int64("n", ordinal).build());
    }

    @Test
    void snapshotRoutesFromAProviderOnAnotherTransport() throws Exception {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(8));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(8))) {
            final List<TableRecord> served = List.of(row("a", 1), row("b", 2), row("c", 3));
            adapter.snapshotServer(TABLE, 7L, request -> served); // tenure epoch 7

            final SnapshotResponse resp = ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(7L))
                    .toCompletableFuture().get(15, TimeUnit.SECONDS);

            assertEquals(7L, resp.leaseEpoch(), "the serving tenure's epoch rides back on the response");
            assertEquals(Map.of("a", 1L, "b", 2L, "c", 3L), state(resp),
                    "every served row must route across the process boundary");
        }
    }

    @Test
    void unfencedRequestAcceptsAnUnfencedProvider() throws Exception {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(8));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(8))) {
            adapter.snapshotServer(TABLE, 0L, request -> List.of(row("a", 1))); // epoch 0 = unfenced

            final SnapshotResponse resp = ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                    .toCompletableFuture().get(15, TimeUnit.SECONDS);

            assertEquals(0L, resp.leaseEpoch());
            assertEquals(Map.of("a", 1L), state(resp));
        }
    }

    @Test
    void fencesASupersededHolderWhoseEpochIsBelowTheRequest() {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(3));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(3))) {
            adapter.snapshotServer(TABLE, 3L, request -> List.of(row("a", 1))); // stale holder, epoch 3

            // The requester expects epoch 5: the epoch-3 holder must NOT answer, so the request times out.
            final ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(5L))
                            .toCompletableFuture().get(15, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, ex.getCause(),
                    "a superseded holder is fenced; the request fails closed via timeout");
        }
    }

    @Test
    void noProviderTimesOut() {
        final String ns = namespace();
        try (KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(3))) {
            final ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                            .toCompletableFuture().get(15, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, ex.getCause());
        }
    }

    @Test
    void aMultiChunkSnapshotReassemblesInOrder() throws Exception {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(20));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(20))) {
            final int count = 2_500; // > SNAPSHOT_CHUNK_ROWS (1000): three chunks
            final List<TableRecord> served = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                served.add(row("k" + i, i));
            }
            adapter.snapshotServer(TABLE, 1L, request -> served);

            final SnapshotResponse resp = ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(1L))
                    .toCompletableFuture().get(30, TimeUnit.SECONDS);

            assertEquals(count, resp.rows().size(), "every row across all chunks must be delivered");
            final Map<String, Long> reassembled = state(resp);
            assertEquals(count, reassembled.size(), "no key may be dropped or duplicated");
            assertEquals(0L, reassembled.get("k0"));
            assertEquals((long) (count - 1), reassembled.get("k" + (count - 1)));
            assertTrue(resp.highWaterSeqByPartition().size() >= 1, "the terminal chunk carries a watermark");
        }
    }

    /** An empty snapshot still completes: its one chunk is the terminal, so the requester is not left waiting. */
    @Test
    void anEmptySnapshotCompletesWithNoRows() throws Exception {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(8));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(8))) {
            adapter.snapshotServer(TABLE, 2L, request -> List.of());

            final SnapshotResponse resp = ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(2L))
                    .toCompletableFuture().get(15, TimeUnit.SECONDS);

            assertEquals(List.of(), resp.rows());
            assertEquals(2L, resp.leaseEpoch());
        }
    }

    /** A provider that throws fails the request with its error, rather than leaving it to time out. */
    @Test
    void aThrowingProviderFailsTheRequestWithItsError() {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(8));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(8))) {
            adapter.snapshotServer(TABLE, 1L, request -> {
                throw new IllegalStateException("store offline");
            });

            final ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(1L))
                            .toCompletableFuture().get(15, TimeUnit.SECONDS));
            assertEquals("snapshot serve failed for " + TABLE + ": java.lang.IllegalStateException: store offline",
                    assertInstanceOf(IllegalStateException.class, ex.getCause()).getMessage());
        }
    }

    /** A snapshot over the row cap is refused with an error, not streamed. */
    @Test
    void aSnapshotOverTheRowCapIsRefusedNotStreamed() {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(8));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(8))) {
            // One row, five million and one times over: the cap is on the count, so no memory is needed.
            adapter.snapshotServer(TABLE, 1L, request -> Collections.nCopies(5_000_001, row("a", 1)));

            final ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(1L))
                            .toCompletableFuture().get(15, TimeUnit.SECONDS));
            assertEquals("snapshot serve failed for " + TABLE + ": snapshot exceeds 5000000 rows",
                    assertInstanceOf(IllegalStateException.class, ex.getCause()).getMessage());
        }
    }

    /**
     * A holder superseded WHILE its provider reads answers nothing, neither what it read nor the error it
     * then threw: the requester fails closed by timeout and re-routes. Superseded here as a step-down does
     * it, by closing the registration. The read returns no rows, so its one chunk is the empty terminal,
     * which only the fence after the read stops (a row would also meet the per-chunk fence). Mutations:
     * drop the fence after the read → the empty terminal arrives; drop the fence before the error chunk →
     * the error arrives. The provider is asked once per round, so the timeout is not a lost request.
     */
    @Test
    void aHolderSupersededDuringItsReadAnswersNeitherRowsNorItsError() {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(3));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(3))) {
            final AtomicInteger asked = new AtomicInteger();
            int rounds = 0;
            for (final boolean throwsAfter : new boolean[] {false, true}) {
                rounds++;
                final AtomicReference<SnapshotServer> registration = new AtomicReference<>();
                registration.set(adapter.snapshotServer(TABLE, 1L, request -> {
                    asked.incrementAndGet();
                    registration.get().close();   // stepped down while the read ran
                    if (throwsAfter) {
                        throw new IllegalStateException("read failed after the step-down");
                    }
                    return List.of();
                }));

                final ExecutionException ex = assertThrows(ExecutionException.class,
                        () -> ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(1L))
                                .toCompletableFuture().get(15, TimeUnit.SECONDS), "throwsAfter " + throwsAfter);
                assertInstanceOf(TimeoutException.class, ex.getCause(),
                        "a superseded holder answered (throwsAfter " + throwsAfter + ")");
                assertEquals(rounds, asked.get(), "the request reached the provider (throwsAfter " + throwsAfter + ")");
            }
        }
    }

    /**
     * A request that is malformed or for another table is dropped, and the consumer serves the next one:
     * the provider is asked only for the valid request. Mutation: drop the guard → the provider is asked
     * for each malformed one too.
     */
    @Test
    void aMalformedRequestIsDroppedAndTheNextIsServed() throws Exception {
        final String ns = namespace();
        final AtomicInteger asked = new AtomicInteger();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(8));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(8));
                KafkaProducer<byte[], byte[]> raw = new KafkaProducer<>(Map.<String, Object>of(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KafkaTestBroker.bootstrapServers()),
                        new ByteArraySerializer(), new ByteArraySerializer())) {
            adapter.snapshotServer(TABLE, 1L, request -> {
                asked.incrementAndGet();
                return List.of(row("a", 1));
            });
            final String requests = ns + ".swp.snap.req." + TABLE;
            final String[][] malformed = {
                {null, TABLE, "ui-client"},            // no correlation id
                {"c-2", TABLE, null},                  // no requester
                {"c-3", "table.other", "ui-client"},   // another table's request on this topic
            };
            for (final String[] request : malformed) {
                final Headers headers = new RecordHeaders();
                header(headers, "swp.snap.corr", request[0]);
                header(headers, "swp.snap.table", request[1]);
                header(headers, "swp.snap.ui", request[2]);
                raw.send(new ProducerRecord<>(requests, 0, (byte[]) null, new byte[0], headers))
                        .get(15, TimeUnit.SECONDS);
            }

            final SnapshotResponse resp = ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(1L))
                    .toCompletableFuture().get(15, TimeUnit.SECONDS);

            assertEquals(Map.of("a", 1L), state(resp), "the valid request after the malformed ones is served");
            assertEquals(1, asked.get(), "the provider was asked for a malformed request");
        }
    }

    private static void header(final Headers headers, final String name, final String value) {
        if (value != null) {
            headers.add(name, value.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static Map<String, Long> state(final SnapshotResponse resp) {
        final Map<String, Long> state = new HashMap<>();
        for (final TableRecord row : resp.rows()) {
            state.put(row.key().value(), row.fields().getLong("n"));
        }
        return state;
    }
}
