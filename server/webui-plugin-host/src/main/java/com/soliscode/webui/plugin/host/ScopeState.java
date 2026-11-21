/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

/**
 * What one materialised scope is currently showing (ADR-0035 §4) — as distinct from the SOURCE's
 * health, which belongs to the whole table.
 *
 * <p>{@link #TRUNCATED} is persistent: the last materialisation was cut, so the rows held for this
 * scope are a prefix of it rather than all of it, and that stays true until an untruncated one
 * clears it. It is not source health — a truncating source is working exactly as it was asked to.
 *
 * <p><strong>{@link #UNREAD} is why this is three values and not a boolean</strong> (slice 5c-i). A
 * scope is registered the moment it is opened, before any snapshot has been taken, and seeding
 * {@code COMPLETE} there asserts that the rows are whole on no authority at all — the very thing
 * {@code SourceRuntime} refuses to do four lines earlier when RE-opening a scope whose rows are
 * still cached. "Nothing is cut" and "nothing has looked" are different answers, and a reader that
 * cannot tell them apart will clear a truncation on behalf of a source that has not spoken.
 *
 * <p>It is not merely tidier: it is the difference between a stale badge that clears and one that
 * does not. A re-opened scope seeded {@code COMPLETE} whose first read finds it whole produces
 * {@code COMPLETE → COMPLETE}, which is not a transition, so nothing wakes and a client still
 * holding {@code incomplete} keeps holding it. From {@code UNREAD} that same read IS a transition.
 *
 * <p>Every reader treats {@code UNREAD} the way it treats an ABSENT state — it says nothing —
 * because the wire has no room for a third value: {@code SUB_STATE} carries a boolean, so "unknown"
 * is expressed by sending no frame and leaving the client holding what it holds.
 *
 * <p>Scope-derived and subscription-addressed: this is the state of a SCOPE, and every subscription
 * reading that scope is told the same thing. A subscription may read SEVERAL — a virtual table has
 * no materialisation of its own, so what it shows is the OR over the scopes its pipeline reads
 * (ADR-0035 slice 5c-ii) — but the state here is always one scope's, and the aggregation happens a
 * tier up where the reading is known.
 *
 * <p>A {@code refreshing} flag lived here for one round and was removed: on a table with a cadence it
 * changes twice a tick, and an indicator that appears and disappears in a toolbar reflows the grid
 * under the pointer. What is left is the state that HOLDS between refreshes, which is the only kind a
 * panel can usefully render.
 */
public enum ScopeState {

    /** Registered, but no snapshot has landed yet — nothing has LOOKED, so nothing is claimed. */
    UNREAD,

    /** The whole scope is held — what an untruncated materialisation reports. */
    COMPLETE,

    /** The rows held are a prefix of the scope. */
    TRUNCATED;

    /**
     * Whether the rows held are a PREFIX of the scope. Only a read that was cut says yes.
     *
     * @return true only for {@link #TRUNCATED}; {@link #UNREAD} answers false
     */
    public boolean incomplete() {
        return this == TRUNCATED;
    }

    /**
     * Whether a materialisation has actually answered for this scope.
     *
     * @return false only for {@link #UNREAD}
     */
    public boolean known() {
        return this != UNREAD;
    }

    static ScopeState of(final boolean truncated) {
        return truncated ? TRUNCATED : COMPLETE;
    }
}
