/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

import java.util.List;
import java.util.Set;

/**
 * Bounded per-principal notification history (notification-service.md §Persistence, #51): backs the
 * client's panel backfill on connect/reconnect and the {@code NOTIFICATION_GAP} heal (doc 08
 * §Notification recovery). Retention is short by design — this is a recovery window, not an archive.
 */
public interface NotificationHistoryRepository {

    /**
     * Appends one audience-principal row. Idempotent on {@code (id, principal)}: an at-least-once
     * redelivery (e.g. the same event re-arriving over the bus) is a no-op, so history never shows a
     * duplicate. The implementation trims the principal's rows to its retention cap on the same call.
     *
     * @param record the row to store, under its one audience principal
     */
    void append(NotificationRecord record);

    /**
     * The recent history visible to a caller: audience-ALL rows ∪ rows for any of {@code roles} ∪ rows
     * for {@code userId}, scoped to {@code appId}, collapsed by {@code id}, newest first, at most
     * {@code limit}. Returned records carry an empty principal (see {@link NotificationRecord}).
     *
     * @param userId the caller's user id, matched against user rows
     * @param roles the caller's roles, matched against role rows
     * @param appId the app whose notifications are read
     * @param limit the most records returned
     * @return the visible records, one per notification {@code id}, newest first
     */
    List<NotificationRecord> recentFor(String userId, Set<String> roles, String appId, int limit);

    /**
     * Age sweep: deletes rows with {@code serverTsMicros < cutoffMicros}; returns the count removed.
     *
     * @param cutoffMicros the oldest timestamp kept, in epoch microseconds
     * @return the number of rows removed, counting each principal's row of an event separately
     */
    int deleteOlderThan(long cutoffMicros);
}
