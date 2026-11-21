/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;

/**
 * How a FORCED subscription drop is reported, and which drops are audited.
 *
 * <p>Extracted from {@code ResumableSession} (#233), which sits at the 2000-line checkstyle cap, and the
 * cap is right about this one: these two emitters are a unit — the distinction between them is a POLICY
 * decision ("do we know this session was not entitled, or only that we could not say?") rather than part
 * of session lifecycle — and they had three callers before this change and five after.
 *
 * <p>The two are not interchangeable, which is the whole reason they are named separately:
 *
 * <ul>
 *   <li>{@link #unauthorized} is a DENIAL. It writes the durable {@code subscription.revoked}
 *       authorization-denial audit event (doc 09, doc 10, #101) and emits
 *       {@code SUBSCRIBE_REJECT{UNAUTHORIZED}}.</li>
 *   <li>{@link #stale} is NOT a denial: the server has torn the stream down and the client should
 *       re-subscribe. It writes NO audit event, because {@code revoked} in a security audit log must mean
 *       "this session was refused", not "this subscription was interrupted".</li>
 * </ul>
 *
 * @param send    emits a frame on this session's socket; buffers-and-loses while detached, which is why
 *                every caller decides for itself whether the socket is bound before calling
 */
record SubscriptionRejects(Emit send, String sessionId, String subject) {

    private static final Logger LOG = LoggerFactory.getLogger(SubscriptionRejects.class);

    /** What a reject needs of the socket, so this type needs nothing else of the session. */
    @FunctionalInterface
    interface Emit {
        void frame(int subId, MsgType type, SubscribeReject payload);
    }

    /**
     * A DENIAL: audit first, then reject.
     *
     * <p>The audit and the app log come FIRST so a failed socket write below cannot lose the record;
     * {@code recordSubscriptionRevoked} never throws (it catches its own sink failures). The gateway is
     * null only before startup, and the app id comes from the metadata service singleton.
     */
    void unauthorized(final List<DroppedSub> dropped, final Set<String> decidedUnder, final String decidedFor) {
        if (dropped.isEmpty()) {
            return;
        }
        final AuditGateway audit = AuditGateway.instance();
        final MetadataService md = MetadataService.instance();
        final String appId = md == null ? "" : md.activeAppId();
        // The roles the DECISION used, handed in rather than re-read here: this runs after the deciding
        // lock was released, so a TOKEN_REFRESH landing in between would otherwise make the audit record
        // roles that are not the roles the denial was computed from — possibly ones that would now pass.
        // `decidedFor`, the socket's address, is handed in for the same reason (ADR-0053 D5).
        final Set<String> held = decidedUnder;
        for (final DroppedSub d : dropped) {
            if (audit != null) {
                audit.recordSubscriptionRevoked(sessionId, decidedFor, subject, appId, d.subId(), d.tableRef(),
                        held);
            }
            LOG.info("SWP forced subscription drop: session={} subject={} subId={} table={} roles={}",
                    sessionId, subject, d.subId(), d.tableRef(), held);
        }
        for (final DroppedSub d : dropped) {
            send.frame(d.subId(), MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SubscribeReject.newBuilder()
                    .setCode(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED)
                    .setMessage("no longer entitled to " + d.tableRef())
                    .build());
        }
    }

    /**
     * NOT a denial: the server dropped this subscription and the client should re-subscribe.
     *
     * <p>Three reasons reach this, and the message says which it can: the table's output schema changed
     * (#45), an activation raced the subscribe's commit (ADR-0035 slice 5c-ii), or — since #233 — a
     * re-authorization could not say what the subscription was bound to, because it landed while the
     * binding was being moved. The last case has no table to name, so the message does not pretend to.
     */
    void stale(final List<DroppedSub> stale) {
        for (final DroppedSub d : stale) {
            LOG.info("SWP stale subscription drop: session={} subId={} table={}",
                    sessionId, d.subId(), d.tableRef());
            send.frame(d.subId(), MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SubscribeReject.newBuilder()
                    .setCode(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_STALE)
                    .setMessage(d.tableRef().isEmpty()
                            ? "subscription dropped; re-subscribe"
                            : "re-subscribe to " + d.tableRef())
                    .build());
        }
    }
}
