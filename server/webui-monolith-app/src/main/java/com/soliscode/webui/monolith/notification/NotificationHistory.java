/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

import java.util.List;
import java.util.Set;

/**
 * The fan-out's port to the recent-notification history (notification-service.md §Persistence, #51):
 * {@link #persist} archives a non-session-audience event (async, bounded, never backpressuring
 * {@code raise()}); {@link #recent} reads the caller's entitlement-scoped history for panel backfill /
 * gap healing. Decouples {@link DefaultNotificationService} from storage the same way
 * {@link SessionRegistry} decouples it from the session implementation.
 */
public interface NotificationHistory {

    /** No history: persist is dropped, recent is empty — the pre-#51 behavior, and the test default. */
    NotificationHistory NOOP = new NotificationHistory() {
        @Override
        public void persist(final NotificationEvent event) {
        }

        @Override
        public List<NotificationEvent> recent(final String userId, final Set<String> roles,
                final String appId, final int limit) {
            return List.of();
        }
    };

    /**
     * Archive {@code event} (already audience-filtered to non-session by the caller).
     *
     * @param event the event to archive; it must not have a {@link Audience.Session} audience
     */
    void persist(NotificationEvent event);

    /**
     * The caller's recent history, newest first, at most {@code limit}: audience-ALL events ∪ events
     * addressed to any of {@code roles} ∪ events addressed to {@code userId}, scoped to {@code appId}.
     * Returned events carry {@link Audience#all()} — the stored audience is not reconstructed (backfill
     * only needs the payload; entitlement scoping already happened in this query).
     *
     * @param userId the caller's subject; events addressed to it are included
     * @param roles  the caller's entitlements snapshot; events addressed to any of them are included
     * @param appId  the application the history is scoped to
     * @param limit  the most events to return
     * @return the matching events, newest first
     */
    List<NotificationEvent> recent(String userId, Set<String> roles, String appId, int limit);
}
