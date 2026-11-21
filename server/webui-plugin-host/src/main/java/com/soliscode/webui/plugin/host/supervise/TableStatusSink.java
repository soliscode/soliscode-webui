/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

import com.soliscode.webui.transport.spi.TableStatus;

/**
 * Where a {@link SourceSupervisor} publishes a table's status on every lifecycle/health transition
 * (plugin-host.md §Supervision). In production this writes onto the Internal Bus (a table-status record
 * the UI servers forward as {@code TABLE_STATUS}); the indirection keeps the supervisor's state machine
 * testable without a transport.
 */
@FunctionalInterface
public interface TableStatusSink {

    /**
     * Publishes one table's new status.
     *
     * @param tableId a table the supervised source serves
     * @param status  the status the transition maps to
     */
    void publish(String tableId, TableStatus status);
}
