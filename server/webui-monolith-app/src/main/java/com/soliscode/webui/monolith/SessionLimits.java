/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.jspecify.annotations.Nullable;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Per-session rate + resource limits (doc 09 §Server-side hardening), policy-configurable via
 * {@code webui.limits.*}. Violations get a typed reject (or, for an oversized frame, a protocol
 * close) so a single client can't exhaust server resources. Container-instantiated endpoints reach
 * it via {@link #instance()}.
 */
@Component
public final class SessionLimits {

    private static volatile @Nullable SessionLimits instance;

    private final int maxSubscriptions;
    private final int maxViewportRows;
    private final int maxFrameBytes;
    private final double subscribesPerSecond;
    private final double refreshesPerSecond;

    /**
     * Reads the {@code webui.limits.*} properties, each clamped to a floor so a misconfiguration cannot lock
     * a session out: {@code max-subscriptions} (default 200, at least 1), {@code max-viewport-rows} (1000,
     * at least 1), {@code max-frame-bytes} (1 MiB, at least 64), {@code subscribes-per-second} (50, at least
     * 1) and {@code refreshes-per-second} (5, at least 1). Publishes this instance for {@link #instance()}.
     *
     * @param env the environment the limits are read from
     */
    public SessionLimits(final Environment env) {
        // Clamp to sane minimums so a misconfiguration (e.g. a zero/fractional rate) can't silently
        // lock out all subscribes or admit an empty viewport/frame budget.
        this.maxSubscriptions =
                Math.max(1, env.getProperty("webui.limits.max-subscriptions", Integer.class, 200));
        this.maxViewportRows =
                Math.max(1, env.getProperty("webui.limits.max-viewport-rows", Integer.class, 1000));
        this.maxFrameBytes =
                Math.max(64, env.getProperty("webui.limits.max-frame-bytes", Integer.class, 1 << 20));
        this.subscribesPerSecond =
                Math.max(1.0, env.getProperty("webui.limits.subscribes-per-second", Double.class, 50.0));
        // Manual refreshes (ADR-0035 slice 4d). Lower than subscribes because each one is a SOURCE
        // read rather than a view over rows already held — and this is only the per-session half:
        // the floor that protects a shared scope from fifty sessions lives beside the source.
        this.refreshesPerSecond =
                Math.max(1.0, env.getProperty("webui.limits.refreshes-per-second", Double.class, 5.0));
        instance = this;
    }

    /**
     * The running limits, or null before startup (container-instantiated endpoints use this).
     *
     * @return the most recently constructed limits, or null before any is
     */
    public static @Nullable SessionLimits instance() {
        return instance;
    }

    /**
     * Manual refreshes a session may ask for per second (slice 4d).
     *
     * @return {@code webui.limits.refreshes-per-second}, at least 1
     */
    public double refreshesPerSecond() {
        return refreshesPerSecond;
    }

    /**
     * Max concurrent subscriptions a session may hold (C3 cap).
     *
     * @return {@code webui.limits.max-subscriptions}, at least 1
     */
    public int maxSubscriptions() {
        return maxSubscriptions;
    }

    /**
     * Max rows a single viewport may request; larger windows are clamped to this.
     *
     * @return {@code webui.limits.max-viewport-rows}, at least 1
     */
    public int maxViewportRows() {
        return maxViewportRows;
    }

    /**
     * Max inbound frame size; a larger frame is a protocol violation (closed).
     *
     * @return {@code webui.limits.max-frame-bytes}, in bytes, at least 64
     */
    public int maxFrameBytes() {
        return maxFrameBytes;
    }

    /**
     * Sustained SUBSCRIBE rate a session may issue (token-bucket capacity = this).
     *
     * @return {@code webui.limits.subscribes-per-second}, at least 1
     */
    public double subscribesPerSecond() {
        return subscribesPerSecond;
    }
}
