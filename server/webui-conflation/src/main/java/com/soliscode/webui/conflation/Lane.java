/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.conflation;

/**
 * Outbound priority lanes per connection, drained in strict declaration order (ADR-0014, D1):
 * command acks beat session control, which beats snapshot chunks, which beat conflated data. Data
 * frames are size-capped so a snapshot cannot starve an ack for more than one frame.
 */
public enum Lane {
    /** Command acknowledgements and results — highest priority (L5 interactivity). */
    COMMAND_ACK,
    /** Session control (resume, heartbeats, status). */
    CONTROL,
    /** Snapshot chunks. */
    SNAPSHOT,
    /** Conflated record data — lowest priority. */
    DATA
}
