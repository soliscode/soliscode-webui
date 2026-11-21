/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * The monolith's explicit drain flag (doc 11 rolling upgrade): when set, readiness reports DOWN so load
 * balancers stop routing new sessions while existing ones finish. It fires automatically at the start of
 * a graceful shutdown ({@link ContextClosedEvent}); it is also the seam an orchestrator can trip ahead of
 * shutdown for a controlled drain (an admin/management trigger for that is a later slice). Off by default
 * (a freshly-started instance is eligible). Complements Spring's built-in readiness state, which Spring
 * also flips to {@code REFUSING_TRAFFIC} during graceful shutdown — both are in the readiness group.
 */
@Component
public final class DrainState {

    private final AtomicBoolean draining = new AtomicBoolean(false);

    /** Creates the flag off: a freshly started instance is eligible for new sessions. */
    public DrainState() {
        // The flag starts false; beginDraining() is the only way to set it.
    }

    /**
     * True once a drain has begun; readiness should report DOWN.
     *
     * @return whether {@link #beginDraining()} has been called; it never resets
     */
    public boolean draining() {
        return draining.get();
    }

    /** Begin draining (idempotent) — an orchestrator's explicit pre-shutdown trigger. */
    public void beginDraining() {
        draining.set(true);
    }

    /** Graceful shutdown has started: drain so the LB drops this instance while in-flight work finishes. */
    @EventListener(ContextClosedEvent.class)
    void onContextClosed() {
        beginDraining();
    }
}
