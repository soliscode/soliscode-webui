package com.soliscode.webui.plugin.host;

/**
 * What one materialised scope is currently showing (ADR-0035 §4) — as distinct from the SOURCE's
 * health, which belongs to the whole table.
 *
 * <p>{@code incomplete} is persistent: the last materialisation was truncated, so the rows held for
 * this scope are a prefix of it rather than all of it, and that stays true until an untruncated one
 * clears it. It is not source health — a truncating source is working exactly as it was asked to.
 *
 * <p>Scope-derived and subscription-addressed: this is the state of a SCOPE, and every subscription
 * reading that scope is told the same thing.
 *
 * <p>A {@code refreshing} flag lived here for one round and was removed: on a table with a cadence it
 * changes twice a tick, and an indicator that appears and disappears in a toolbar reflows the grid
 * under the pointer. What is left is the state that HOLDS between refreshes, which is the only kind a
 * panel can usefully render.
 */
public record ScopeState(boolean incomplete) {

    /** The whole scope is held — what an untruncated materialisation reports. */
    public static final ScopeState COMPLETE = new ScopeState(false);

    /** The rows held are a prefix of the scope. */
    public static final ScopeState TRUNCATED = new ScopeState(true);

    static ScopeState of(final boolean truncated) {
        return truncated ? TRUNCATED : COMPLETE;
    }
}
