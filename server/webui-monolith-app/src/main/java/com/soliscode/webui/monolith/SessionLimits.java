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

    /** The running limits, or null before startup (container-instantiated endpoints use this). */
    public static @Nullable SessionLimits instance() {
        return instance;
    }

    /** Manual refreshes a session may ask for per second (slice 4d). */
    public double refreshesPerSecond() {
        return refreshesPerSecond;
    }

    /** Max concurrent subscriptions a session may hold (C3 cap). */
    public int maxSubscriptions() {
        return maxSubscriptions;
    }

    /** Max rows a single viewport may request; larger windows are clamped to this. */
    public int maxViewportRows() {
        return maxViewportRows;
    }

    /** Max inbound frame size; a larger frame is a protocol violation (closed). */
    public int maxFrameBytes() {
        return maxFrameBytes;
    }

    /** Sustained SUBSCRIBE rate a session may issue (token-bucket capacity = this). */
    public double subscribesPerSecond() {
        return subscribesPerSecond;
    }
}
