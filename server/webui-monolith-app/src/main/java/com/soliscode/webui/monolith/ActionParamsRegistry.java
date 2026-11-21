/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.jspecify.annotations.Nullable;

/**
 * Where a deployment binds its {@link ActionParamsService} (ADR-0029 §7, #148 slice 6).
 *
 * <p>A service locator rather than injection, for the reason {@code MetadataService.instance()} is
 * one: the WebSocket endpoint is <strong>container-instantiated</strong>, so it cannot be given
 * dependencies. This is the same pattern, kept deliberately small.
 *
 * <p><strong>Nothing binds one yet</strong>, and the seam exists so that the frame handler has a
 * caller and the capability has something real to be gated on. Without a binder, `bindActionParams`
 * would be an export with no call site — and this repo's own history says an unwired seam is how a
 * feature ships looking done (#145's `setOverride` had no callers at all; #143's optional wiring was
 * forgotten wherever nobody looked). The wiring is here now, so slice 7 supplies a servicer rather
 * than also discovering where it goes.
 *
 * <p>Binding must happen before a session sends WELCOME, because the capability is advertised from
 * it. A servicer bound afterwards leaves every already-connected client believing the deployment has
 * no such feature — which it will keep believing, because it never asks again.
 */
public final class ActionParamsRegistry {

    private static volatile @Nullable ActionParamsService service;

    private ActionParamsRegistry() {
    }

    /**
     * Bind the deployment's servicer. Idempotent; the last binding wins.
     *
     * @param servicer the servicer every session's ACTION_PARAMS_GET is routed to
     */
    public static void bind(final ActionParamsService servicer) {
        service = servicer;
    }

    /**
     * The bound servicer, or {@code null} when this deployment services no action parameters.
     *
     * @return the last servicer bound, or {@code null} if none has been
     */
    public static @Nullable ActionParamsService instance() {
        return service;
    }
}
