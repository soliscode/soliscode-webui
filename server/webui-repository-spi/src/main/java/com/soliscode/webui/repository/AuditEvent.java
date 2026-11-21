/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

import java.util.UUID;

/**
 * One audit record (repository-and-audit.md §audit; doc 10 §User-action audit). A row of the
 * append-only {@code audit_event} table: a client- or server-originated semantic action, enriched with
 * identity + server receive time. {@code detailJson} is an opaque JSON object string (already redacted
 * of {@code sensitive} params at capture, doc 09); stored verbatim as {@code detail_json} and parsed
 * application-side, so the model carries no Jackson dependency.
 *
 * @param id          unique event id (client-generated or server-assigned)
 * @param tsMicros    client/source event time, epoch microseconds
 * @param serverTsMicros server receive time, epoch microseconds (the audit-order key)
 * @param userId      authenticated subject (OIDC {@code sub}); empty for pre-auth events
 * @param sessionId   originating SWP session id; empty if none
 * @param sourceIp    the socket's source address as the container resolved it (ADR-0053): an IP literal,
 *                    {@code "invalid"} if the container's value was not one, or empty when the row has no
 *                    one socket
 * @param appId       application id the action occurred under; empty if not app-scoped
 * @param action      semantic action key, e.g. {@code "panel.open"}, {@code "command.submit"}
 * @param severity    {@link AuditSeverity}
 * @param detailJson  action-specific JSON object string; empty when there is no detail
 */
public record AuditEvent(
        UUID id,
        long tsMicros,
        long serverTsMicros,
        String userId,
        String sessionId,
        String sourceIp,
        String appId,
        String action,
        AuditSeverity severity,
        String detailJson) {
}
