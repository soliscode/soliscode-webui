/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

import java.util.Collection;

/** The set of connected sessions the fan-out resolves an audience against (adapts SessionManager). */
public interface SessionRegistry {

    /**
     * The sessions registered now, including detached ones still inside the resume window; the fan-out
     * skips inactive ones itself.
     *
     * @return a view of each registered session
     */
    Collection<SessionView> sessions();
}
