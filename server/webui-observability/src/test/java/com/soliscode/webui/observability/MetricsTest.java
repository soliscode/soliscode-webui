/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.observability;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.protocol.generated.v1.MsgType;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MetricsTest {

    @Test
    void mapsStreamingRowDataToTheDataLane() {
        assertEquals(Metrics.LANE_DATA, Metrics.frameLane(MsgType.MSG_TYPE_DELTA));
    }

    @Test
    void mapsInitialStateToTheSnapshotLane() {
        assertEquals(Metrics.LANE_SNAPSHOT, Metrics.frameLane(MsgType.MSG_TYPE_SNAPSHOT));
    }

    @Test
    void mapsCommandResultsToTheCommandLane() {
        assertEquals(Metrics.LANE_COMMAND, Metrics.frameLane(MsgType.MSG_TYPE_COMMAND_ACK));
        assertEquals(Metrics.LANE_COMMAND, Metrics.frameLane(MsgType.MSG_TYPE_COMMAND_RESULT));
        assertEquals(Metrics.LANE_COMMAND, Metrics.frameLane(MsgType.MSG_TYPE_COMMAND_REJECT));
        assertEquals(Metrics.LANE_COMMAND, Metrics.frameLane(MsgType.MSG_TYPE_COMMAND_TIMEOUT));
    }

    @Test
    void mapsEverythingElseToTheControlLane() {
        assertEquals(Metrics.LANE_CONTROL, Metrics.frameLane(MsgType.MSG_TYPE_WELCOME));
        assertEquals(Metrics.LANE_CONTROL, Metrics.frameLane(MsgType.MSG_TYPE_SUBSCRIBED));
        assertEquals(Metrics.LANE_CONTROL, Metrics.frameLane(MsgType.MSG_TYPE_NOTIFICATION));
        assertEquals(Metrics.LANE_CONTROL, Metrics.frameLane(MsgType.MSG_TYPE_PONG));
    }
}
