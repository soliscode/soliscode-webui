/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

/**
 * One persisted notification-history row (notification-service.md §Persistence, #51): a notification
 * event under ONE audience principal. A multi-principal event (role set, user set) is appended as N
 * records sharing the same {@code id}; the read side collapses them. Principal encoding: {@code userId}
 * set → a user row; {@code role} set → a role row; both empty → an audience-ALL row (empty string, not
 * null — the store needs the principal in a primary key, and SQL NULLs are distinct in unique keys).
 *
 * <p>{@code eventJson} is the serialized notification payload, opaque to the repository — the caller
 * owns the (de)serialization. {@code serverTsMicros} is the event's producer-stamped timestamp (epoch
 * microseconds); history reads order by it, newest first. Reads return records with an empty principal
 * (the collapse loses which row matched — irrelevant to backfill).
 *
 * @param id the notification event's id, shared by the rows of one event
 * @param userId the user of a user row; empty otherwise (null is normalised to empty)
 * @param role the role of a role row; empty otherwise (null is normalised to empty)
 * @param appId the app the notification was raised in
 * @param eventJson the serialized notification payload, opaque to the repository
 * @param serverTsMicros the event's producer-stamped timestamp, in epoch microseconds
 */
public record NotificationRecord(
        String id,
        String userId,
        String role,
        String appId,
        String eventJson,
        long serverTsMicros) {

    /** Normalises a null {@code userId} or {@code role} to the empty string. */
    public NotificationRecord {
        userId = userId == null ? "" : userId;
        role = role == null ? "" : role;
    }
}
