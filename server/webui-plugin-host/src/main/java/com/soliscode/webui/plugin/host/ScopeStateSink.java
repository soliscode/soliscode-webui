/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import com.soliscode.webui.transport.spi.TableScope;

/**
 * Told that a scope's {@link ScopeState} CHANGED — never what it changed to (ADR-0035 §4).
 *
 * <p>The address and not the value, deliberately, and for the reason slice 4b arrived at the hard
 * way: a value carried through an asynchronous fan-out can be delivered out of order, and a client
 * left holding the older of two states has nothing to correct it. The reader calls
 * {@link DefaultPluginHost#scopeState} when it actually sends, so the frame carries the fact that is
 * true at the moment it goes out and the delivery order stops mattering.
 *
 * <p>Which makes this a WAKE, not an event stream. A refresh that begins and ends between two sends
 * is therefore never reported — the right outcome rather than a gap to engineer around, because the
 * signal exists to explain a wait and there was none.
 */
@FunctionalInterface
public interface ScopeStateSink {

    /**
     * Wakes the reader for one scope; the reader then reads the current state itself.
     *
     * @param scope the scope whose state changed
     */
    void changed(TableScope scope);
}
