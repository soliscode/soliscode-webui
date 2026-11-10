package com.soliscode.webui.plugin.spi;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.Config;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;

/**
 * What every plugin has, whichever SPI it implements (ADR-0029 §8, #148 slice 7).
 *
 * <p>Extracted so a plugin implementing BOTH {@code DataSourcePlugin} and {@link ActionPlugin} has
 * exactly ONE lifecycle. Two would mean two {@code init}/{@code start}/{@code stop} pairs over one
 * set of resources, and a {@code stop()} on one leaving the other live — which is not a contract
 * anyone can implement correctly.
 *
 * <p>It also gives an <strong>action-only</strong> plugin somewhere to open its resources. A servicer
 * with no lifecycle could hold no connection pool, which would make the action SPI useful only for
 * plugins that already had a data-source half — the opposite of separating the two.
 *
 * <p><strong>The package is deliberately neutral.</strong> {@code ...datasource.spi} would have cost
 * nothing today — it is already parent-pinned and already shade-excluded — but a package name is ABI:
 * it is half of the {@code META-INF/services/<fqcn>} file name every plugin jar ships. Renaming it
 * once plugins exist is a breaking migration, not the mechanical edit it looks like. {@code
 * DataSourcePlugin} stays where it is for exactly the same reason; moving it is its own deliberate
 * change.
 *
 * <p>Extracting these methods from {@code DataSourcePlugin} is source- and binary-compatible: an
 * implementor still implements the same signatures, and a call site still resolves them.
 */
public interface Plugin {

    /**
     * What this plugin is, and which SPI versions it implements. One descriptor per plugin, not per
     * interface — the versions inside it are per interface.
     *
     * @return this plugin's descriptor
     */
    PluginDescriptor descriptor();

    /**
     * Called once before {@link #start()} with host services. The context is valid from this call until
     * {@link #stop()} is invoked; the plugin must not use it from a callback that could still run after
     * stop() (an in-flight run delivers to its listener, not the context).
     *
     * @param ctx the host services for this source instance
     */
    void init(PluginContext ctx);

    /** Begins serving; after this the host may invoke declared capabilities. */
    void start();

    /**
     * Stops serving and releases resources. Idempotent; the host enforces a deadline.
     *
     * <p>stop() cancels future work and must cease delivery <em>promptly</em>, but need not be
     * synchronous with respect to an <em>already in-flight</em> callback. The host runs stop()
     * fire-and-forget so a wedged plugin cannot stall supervision, and uses listener fencing as the
     * strict cutoff. A caller that needs "no callback after this point" must fence the listener.
     */
    void stop();

    /**
     * Cheap, non-blocking health for host polling; safe to call concurrently with anything.
     *
     * @return the plugin's current health
     */
    HealthStatus health();

    /**
     * Execute a command, replying through {@code callback} exactly once (terminal) per its contract:
     * {@code PENDING → (ACKED) → RESULT | REJECT}, with the host bounding the deadline.
     *
     * <p><strong>Here, not on either subinterface</strong> (ADR-0029 §8). Command execution is no
     * longer intrinsically a data-source operation — it is one interaction protocol used by whichever
     * configured instance owns the command's source. Declaring it on both subinterfaces would give a
     * both-implementing plugin two inherited defaults with one signature (which does not compile) and,
     * worse, would give the host two handlers to choose between: two eligible servicers for one command
     * is precisely the drift this split exists to remove. One method, one dispatch, nothing to get wrong.
     *
     * <p><strong>Declaring it does not make a plugin eligible for it.</strong> Eligibility stays
     * role-specific: a {@code DataSourcePlugin} must declare {@link Capability#COMMAND}, while
     * implementing {@link ActionPlugin} IS the declaration and needs no capability. The default throws,
     * so a plugin that is routed a command it never claimed fails loudly rather than silently.
     *
     * @param command  the command to run, with its parameters and deadline
     * @param callback where the plugin reports the outcome
     * @throws UnsupportedOperationException by default, for a plugin that does not execute commands
     */
    default void execute(final CommandRequest command, final CommandCallback callback) {
        throw new UnsupportedOperationException(
                "command execution not supported by plugin " + descriptor().pluginId());
    }

    /**
     * Adopt a live config change without a restart (ADR-0021 / O7). The host calls this — while the
     * plugin is running — only when a source's config changes and every changed key is in
     * {@code PluginDescriptor.patchableConfigKeys()}. Must be non-blocking, like {@link #health()}.
     *
     * @param newConfig the source's whole config after the change
     */
    default void reconfigure(final Config newConfig) {
        // No-op: plugins declaring patchable keys override this to apply them live.
    }
}
