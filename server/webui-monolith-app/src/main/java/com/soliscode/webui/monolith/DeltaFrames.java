/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.math.BigDecimal;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.google.protobuf.ByteString;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.protocol.generated.v1.Delta;
import com.soliscode.webui.protocol.generated.v1.FieldValue;
import com.soliscode.webui.protocol.generated.v1.Row;
import com.soliscode.webui.protocol.generated.v1.RowMove;
import com.soliscode.webui.protocol.generated.v1.RowRef;
import com.soliscode.webui.view.ViewDelta;

/**
 * How a batch of view deltas becomes a {@code DELTA} frame.
 *
 * <p>Extracted unchanged from {@code ResumableSession} (#197), which sits nine lines under the 2000-line
 * checkstyle cap, and the cap is right about this one: these are pure functions from view values to
 * protobuf, holding no session state and reading no field — the same property that earned
 * {@link SubscriptionSweep} and {@link SubscriptionRejects} their own files, and the reason this one is
 * testable without a socket. {@code SwpDeltaMappingTest} already tested it as a static, which is the
 * evidence it never belonged to the session.
 *
 * <p>No behaviour changes with the move. The freshness stamp stays where it was — on the frame, taken as
 * the frame is built — because it means "when the server emitted this", not "when the rows changed".
 */
final class DeltaFrames {

    private DeltaFrames() {
    }

    static Delta buildDelta(final List<ViewDelta> batch, final long totalRows) {
        final Delta.Builder delta = Delta.newBuilder();
        for (final ViewDelta event : batch) {
            switch (event) {
                case ViewDelta.Enter enter ->
                        delta.addUpserts(toRow(enter.rank(), enter.key(), enter.fields()));
                case ViewDelta.Patch patch ->
                        delta.addPatches(toRow(patch.rank(), patch.key(), patch.changed()));
                case ViewDelta.Leave leave -> delta.addDeletes(RowRef.newBuilder()
                        .setIndex(leave.rank()).setKey(leave.key().value()).build());
                case ViewDelta.Move move -> delta.addMoves(RowMove.newBuilder()
                        .setFromIndex(move.fromRank()).setToIndex(move.toRank())
                        .setKey(move.key().value()).build());
                case ViewDelta.TotalRows ignored -> { /* folded into totalRows by the caller */ }
            }
        }
        return delta.setTotalRows(totalRows).setFreshnessTs(System.currentTimeMillis() * 1_000L).build();
    }

    private static Row toRow(final int index, final RecordKey key, final FieldMap fields) {
        final Row.Builder row = Row.newBuilder().setIndex(index).setKey(key.value());
        for (final String column : fields.columns()) {
            row.putFields(column, toFieldValue(fields.get(column)));
        }
        return row.build();
    }

    private static FieldValue toFieldValue(final @Nullable Object value) {
        final FieldValue.Builder fv = FieldValue.newBuilder();
        if (value instanceof final String s) {
            fv.setStringValue(s);
        } else if (value instanceof final Long l) {
            fv.setInt64Value(l);
        } else if (value instanceof final Double d) {
            fv.setFloat64Value(d);
        } else if (value instanceof final BigDecimal bd) {
            fv.setDecimalValue(bd.toPlainString());
        } else if (value instanceof final Boolean b) {
            fv.setBoolValue(b);
        } else if (value instanceof final byte[] bytes) {
            fv.setBytesValue(ByteString.copyFrom(bytes));
        }
        return fv.build();
    }
}
