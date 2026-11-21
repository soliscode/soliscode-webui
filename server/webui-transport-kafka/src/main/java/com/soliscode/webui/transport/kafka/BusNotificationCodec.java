/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.util.List;

import com.google.protobuf.InvalidProtocolBufferException;
import com.soliscode.webui.transport.spi.BusNotification;
import com.soliscode.webui.transport.spi.BusNotificationAction;

/**
 * Serializes a {@link BusNotification} to/from the {@code com.soliscode.webui.bus.generated.v1.BusNotification}
 * Protobuf carried as the Kafka message value on {@code swp.notify.<group>} (notification-service.md;
 * issue #52). Distinct from the client SWP {@code Notification}: the bus schema carries the raising
 * {@code sourceId} and stays an internal transport carrier. Decode is defensive (bytes come from another
 * process/version), throwing on malformed input rather than silently dropping payload.
 */
public final class BusNotificationCodec {

    private BusNotificationCodec() {
    }

    /**
     * Encodes a notification to the bus message value.
     *
     * @param notification the notification to carry; a null string field, its own or an action's, is
     *     encoded as empty
     * @return the serialized {@code bus.v1.BusNotification}
     */
    public static byte[] encode(final BusNotification notification) {
        final com.soliscode.webui.bus.generated.v1.BusNotification.Builder builder =
                com.soliscode.webui.bus.generated.v1.BusNotification.newBuilder()
                        .setId(nz(notification.id()))
                        .setSourceId(nz(notification.sourceId()))
                        .setSeverity(nz(notification.severity()))
                        .setTitle(nz(notification.title()))
                        .setBody(nz(notification.body()))
                        .setEventClass(nz(notification.eventClass()))
                        .setTsMicros(notification.tsMicros());
        for (final BusNotificationAction action : notification.actions()) {
            builder.addActions(com.soliscode.webui.bus.generated.v1.BusNotificationAction.newBuilder()
                    .setType(nz(action.type()))
                    .setLabel(nz(action.label()))
                    .setTarget(nz(action.target()))
                    .build());
        }
        return builder.build().toByteArray();
    }

    /**
     * Decodes a bus message value back to a notification; throws on malformed input.
     *
     * @param bytes a Kafka message value from {@code swp.notify.<group>}
     * @return the decoded notification; its absent string fields are empty, never null
     * @throws IllegalArgumentException if {@code bytes} is not a {@code BusNotification}, or its id is empty
     */
    public static BusNotification decode(final byte[] bytes) {
        try {
            final com.soliscode.webui.bus.generated.v1.BusNotification proto =
                    com.soliscode.webui.bus.generated.v1.BusNotification.parseFrom(bytes);
            // Reject a blank id: proto3 treats an empty message as valid (all defaults), and an empty-id
            // notification would defeat client dedupe. A well-formed publisher always stamps an id.
            if (proto.getId().isEmpty()) {
                throw new IllegalArgumentException("BusNotification with blank id");
            }
            final List<BusNotificationAction> actions = proto.getActionsList().stream()
                    .map(action -> new BusNotificationAction(
                            action.getType(), action.getLabel(), action.getTarget()))
                    .toList();
            return new BusNotification(proto.getId(), proto.getSourceId(), proto.getSeverity(),
                    proto.getTitle(), proto.getBody(), proto.getEventClass(), actions, proto.getTsMicros());
        } catch (final InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("malformed BusNotification", e);
        }
    }

    private static String nz(final String value) {
        return value == null ? "" : value;
    }
}
