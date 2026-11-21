/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

import java.util.List;

/**
 * The audit pipeline SPI (repository-and-audit.md; doc 10). Two paths, both kept deliberately narrow so
 * a Phase-2 Kafka→ClickHouse sink can swap in by config, not code (the batch-of-events shape is the
 * stable contract):
 *
 * <ul>
 *   <li>{@link #write} — the async path: a batch of events is handed off for durable write. Callers use
 *       this for high-volume, non-security-critical events (client {@code ACTION_LOG}); an async sink
 *       buffers + drains and never backpressures the data path (overflow is counted, not blocked).
 *   <li>{@link #writeSync} — the security-critical path: the single event is durable before the call
 *       returns (login/logout, command submission, authz denials, …). Throws on failure so the caller
 *       (e.g. the command-audit bridge) can decide the disposition — degrade to async with an alarm, or
 *       drop — rather than the sink silently swallowing a security event.
 * </ul>
 */
public interface AuditSink {

    /**
     * Durably write a batch (async path). May throw if the underlying sink is unavailable.
     *
     * @param batch the events to write, in the order the caller supplies them (which need not be the order
     *              they occurred)
     */
    void write(List<AuditEvent> batch);

    /**
     * Durably write one security-critical event before returning. Throws on write failure.
     *
     * @param event the security-critical event, durable once this returns normally
     */
    void writeSync(AuditEvent event);
}
