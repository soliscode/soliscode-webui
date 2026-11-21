/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The transport's value types: what each constructor refuses, copies and defaults. */
class TransportValuesTest {

    private static final UUID ROUTE = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Test
    void aTableScopeNeedsANonBlankTableAndParams() {
        assertThrows(NullPointerException.class, () -> new TableScope(null, FieldMap.empty()));
        assertThrows(NullPointerException.class, () -> new TableScope("orders", null));
        final IllegalArgumentException blank =
                assertThrows(IllegalArgumentException.class, () -> TableScope.unscoped("  "));
        assertEquals("tableId must not be blank", blank.getMessage());
    }

    @Test
    void scopesAreValuesComparedByTableAndParams() {
        final FieldMap dirA = FieldMap.builder().string("dir", "/a").build();
        final TableScope scoped = new TableScope("files", dirA);

        assertEquals(scoped, new TableScope("files", FieldMap.builder().string("dir", "/a").build()));
        assertNotEquals(scoped, new TableScope("files", FieldMap.builder().string("dir", "/b").build()));
        assertFalse(scoped.isUnscoped());
        assertTrue(TableScope.unscoped("files").isUnscoped());
        assertEquals(FieldMap.empty(), TableScope.unscoped("files").params());
    }

    @Test
    void tableStatusFactoriesCarryTheirStateAndDetail() {
        assertEquals(new TableStatus(TableStatus.State.LIVE, ""), TableStatus.live());
        assertEquals(new TableStatus(TableStatus.State.STALE, "restarting"), TableStatus.stale("restarting"));
        assertEquals(new TableStatus(TableStatus.State.ERROR, "budget exhausted"),
                TableStatus.error("budget exhausted"));
    }

    @Test
    void snapshotRequestsDefaultToUnfencedAndWholeTable() {
        assertEquals(new SnapshotRequest(0L, FieldMap.empty()), new SnapshotRequest());
        assertEquals(new SnapshotRequest(4L, FieldMap.empty()), new SnapshotRequest(4L));
        assertThrows(NullPointerException.class, () -> new SnapshotRequest(1L, null));
    }

    @Test
    void aSnapshotResponseCopiesItsRowsAndWatermark() {
        final List<TableRecord> rows = new ArrayList<>();
        rows.add(new TableRecord("orders", RecordKey.of("k1"), 1L, 10L, FieldMap.empty()));
        final Map<Integer, Long> watermark = new HashMap<>(Map.of(0, 1L));

        final SnapshotResponse response = new SnapshotResponse(rows, watermark, false);
        rows.clear();
        watermark.put(1, 5L);

        assertEquals(1, response.rows().size(), "later changes to the caller's list do not reach the response");
        assertEquals(Map.of(0, 1L), response.highWaterSeqByPartition());
        assertEquals(0L, response.leaseEpoch(), "the three-argument form is unfenced");
        assertThrows(UnsupportedOperationException.class, () -> response.rows().clear());
        assertThrows(NullPointerException.class, () -> new SnapshotResponse(null, Map.of(), false, 1L));
        assertThrows(NullPointerException.class, () -> new SnapshotResponse(List.of(), null, false, 1L));
    }

    @Test
    void aCommandEnvelopeRefusesMissingAndBlankParts() {
        assertThrows(NullPointerException.class, () -> envelope(null, "src", Duration.ofSeconds(1)));
        assertThrows(NullPointerException.class, () -> envelope("cmd", null, Duration.ofSeconds(1)));
        assertThrows(NullPointerException.class, () -> envelope("cmd", "src", null));
        assertEquals("commandId must not be blank", assertThrows(IllegalArgumentException.class,
                () -> envelope(" ", "src", Duration.ofSeconds(1))).getMessage());
        assertEquals("sourceId must not be blank", assertThrows(IllegalArgumentException.class,
                () -> envelope("cmd", "", Duration.ofSeconds(1))).getMessage());
        assertThrows(NullPointerException.class, () -> new CommandEnvelope("cmd", "src", ROUTE, 1L, "s",
                FieldMap.empty(), Map.of(), Duration.ofSeconds(1), null));
    }

    @Test
    void aCommandEnvelopeNeedsAPositiveTimeout() {
        assertEquals("timeout must be positive: PT0S", assertThrows(IllegalArgumentException.class,
                () -> envelope("cmd", "src", Duration.ZERO)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> envelope("cmd", "src", Duration.ofMillis(-1)));
    }

    @Test
    void aCommandEnvelopeCopiesItsTraceContextAndRefreshes() {
        final Map<String, String> trace = new HashMap<>(Map.of("traceparent", "00-abc-01"));
        final List<CommandEnvelope.TableRef> refreshes =
                new ArrayList<>(List.of(new CommandEnvelope.TableRef("src", "orders")));

        final CommandEnvelope envelope = new CommandEnvelope("cmd", "src", ROUTE, 3L, "session",
                FieldMap.empty(), trace, Duration.ofSeconds(5), refreshes);
        trace.clear();
        refreshes.clear();

        assertEquals(Map.of("traceparent", "00-abc-01"), envelope.traceContext());
        assertEquals(List.of(new CommandEnvelope.TableRef("src", "orders")), envelope.refreshes());
        assertThrows(NullPointerException.class, () -> new CommandEnvelope.TableRef(null, "orders"));
        assertThrows(NullPointerException.class, () -> new CommandEnvelope.TableRef("src", null));
    }

    @Test
    void commandRepliesRefuseMissingPartsAndCopyFieldErrors() {
        assertEquals(ROUTE, new CommandReply.Result(ROUTE, FieldMap.empty()).routeId());
        assertThrows(NullPointerException.class, () -> new CommandReply.Result(null, FieldMap.empty()));
        assertThrows(NullPointerException.class, () -> new CommandReply.Result(ROUTE, null));

        final List<CommandReply.CommandFieldError> errors =
                new ArrayList<>(List.of(new CommandReply.CommandFieldError("qty", "must be positive")));
        final CommandReply.Reject reject = new CommandReply.Reject(ROUTE, "INVALID", "bad params", errors);
        errors.clear();

        assertEquals(List.of(new CommandReply.CommandFieldError("qty", "must be positive")), reject.fieldErrors());
        assertThrows(NullPointerException.class,
                () -> new CommandReply.Reject(ROUTE, null, "m", List.of()));
        assertThrows(NullPointerException.class,
                () -> new CommandReply.Reject(ROUTE, "C", null, List.of()));
        assertThrows(NullPointerException.class,
                () -> new CommandReply.Reject(ROUTE, "C", "m", null));
        assertThrows(NullPointerException.class, () -> new CommandReply.CommandFieldError(null, "m"));
        assertThrows(NullPointerException.class, () -> new CommandReply.CommandFieldError("f", null));
    }

    @Test
    void aBusNotificationTreatsMissingActionsAsNoneAndCopiesTheRest() {
        final BusNotification none = notification(null);
        assertEquals(List.of(), none.actions());

        final List<BusNotificationAction> actions =
                new ArrayList<>(List.of(new BusNotificationAction("open-panel", "Open", "orders")));
        final BusNotification some = notification(actions);
        actions.clear();

        assertEquals(List.of(new BusNotificationAction("open-panel", "Open", "orders")), some.actions());
        assertThrows(UnsupportedOperationException.class, () -> some.actions().clear());
    }

    private static CommandEnvelope envelope(final String commandId, final String sourceId, final Duration timeout) {
        return new CommandEnvelope(commandId, sourceId, ROUTE, 1L, "session", FieldMap.empty(), Map.of(), timeout,
                List.of());
    }

    private static BusNotification notification(final List<BusNotificationAction> actions) {
        return new BusNotification("n1", "src", "INFO", "Title", "Body", "notification.info", actions, 1L);
    }
}
