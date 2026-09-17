package com.soliscode.webui.plugin.host;

/**
 * What one materialised scope is currently showing (ADR-0035 §4) — as distinct from the SOURCE's
 * health, which belongs to the whole table.
 *
 * <p>Two values with two lifetimes. {@code refreshing} is transient: a re-materialisation is in
 * flight, and it is true only for as long as that takes. {@code incomplete} is persistent: the last
 * materialisation was truncated, so the rows held for this scope are a prefix of it rather than all
 * of it, and that stays true until an untruncated one clears it. Neither is source health — a
 * refreshing source is working, and a truncating one is working exactly as it was asked to.
 *
 * <p>Scope-derived and subscription-addressed: this is the state of a SCOPE, and every subscription
 * reading that scope is told the same pair.
 */
public record ScopeState(boolean refreshing, boolean incomplete) {

    /** Nothing in flight, nothing cut — what a scope with no materialisation history reports. */
    public static final ScopeState IDLE = new ScopeState(false, false);

    ScopeState refreshing(final boolean inFlight) {
        return new ScopeState(inFlight, incomplete);
    }

    ScopeState incomplete(final boolean cut) {
        return new ScopeState(refreshing, cut);
    }
}
